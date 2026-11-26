package top.keiskei.superagent.sdk.core;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class AttachmentContentExtractorTest {
    @Test
    void extractsPdfText() throws Exception {
        byte[] pdf;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 720);
                content.showText("Quarterly revenue is 42");
                content.endText();
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.save(output);
            pdf = output.toByteArray();
        }

        assertThat(extract("application/pdf", pdf)).contains("Quarterly revenue is 42");
    }

    @Test
    void extractsWordAndSpreadsheetTextFromOpenXmlContainers() throws Exception {
        byte[] docx = openXml("word/document.xml", """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>Revenue report</w:t></w:r></w:p></w:body>
                </w:document>
                """);
        byte[] xlsx = openXml("xl/sharedStrings.xml", """
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <si><t>North</t></si><si><t>42</t></si>
                </sst>
                """);

        assertThat(extract("application/vnd.openxmlformats-officedocument.wordprocessingml.document", docx))
                .contains("Revenue report");
        assertThat(extract("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx))
                .contains("North", "42");
    }

    @Test
    void rejectsEncryptedPdfAndExternalXmlEntities() throws Exception {
        byte[] encrypted;
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.protect(new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy("owner", "user",
                    new org.apache.pdfbox.pdmodel.encryption.AccessPermission()));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.save(output);
            encrypted = output.toByteArray();
        }
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> extract("application/pdf", encrypted)))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("Encrypted PDF");

        byte[] xml = openXml("word/document.xml", """
                <!DOCTYPE doc [<!ENTITY external SYSTEM "file:///etc/passwd">]>
                <doc>&external;</doc>
                """);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> extract(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", xml)))
                .isInstanceOf(SuperAgentException.class);
    }

    private static String extract(String mimeType, byte[] content) {
        AttachmentRef attachment = new AttachmentRef("attachment", "tenant", "session", "file", mimeType,
                content.length, "sha256", Instant.now(), Instant.now().plusSeconds(60));
        return AttachmentContentExtractor.extract(attachment, content);
    }

    private static byte[] openXml(String entryName, String xml) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(xml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return output.toByteArray();
    }
}
