package top.keiskei.superagent.sdk.core;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class AttachmentContentExtractor {
    static final int MAX_CHARACTERS = 256 * 1024;
    private static final int MAX_CONTAINER_ENTRIES = 4096;
    private static final long MAX_CONTAINER_ENTRY_SIZE = 64L * 1024 * 1024;
    private static final long MAX_CONTAINER_TOTAL_SIZE = 256L * 1024 * 1024;
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String PDF = "application/pdf";

    private AttachmentContentExtractor() { }

    static String extract(AttachmentRef attachment, byte[] content) {
        return switch (attachment.mimeType()) {
            case "text/plain", "text/csv", "application/json" -> new String(content, StandardCharsets.UTF_8);
            case PDF -> extractPdf(content);
            case DOCX, XLSX -> extractOpenXml(content, attachment.mimeType());
            default -> throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                    "Attachment content cannot be extracted as text: " + attachment.mimeType());
        };
    }

    private static String extractPdf(byte[] content) {
        try (PDDocument document = Loader.loadPDF(content)) {
            if (document.isEncrypted()) {
                throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Encrypted PDF attachments are not supported");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setStartPage(1);
            stripper.setEndPage(Math.min(64, document.getNumberOfPages()));
            BoundedWriter writer = new BoundedWriter(MAX_CHARACTERS);
            stripper.writeText(document, writer);
            writer.flush();
            return writer.toString();
        } catch (SuperAgentException error) {
            throw error;
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException error) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Encrypted PDF attachments are not supported");
        } catch (IOException | RuntimeException error) {
            SuperAgentException failure = new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "PDF attachment could not be read");
            failure.initCause(error);
            throw failure;
        }
    }

    private static String extractOpenXml(byte[] content, String mimeType) {
        Set<String> allowed = new HashSet<>();
        if (DOCX.equals(mimeType)) {
            allowed.add("word/document.xml");
            allowed.add("word/footnotes.xml");
            allowed.add("word/endnotes.xml");
        } else {
            allowed.add("xl/sharedStrings.xml");
        }
        StringBuilder text = new StringBuilder();
        long total = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_CONTAINER_ENTRIES) throw containerFailure("too many entries");
                String name = entry.getName();
                boolean wanted = allowed.contains(name) || XLSX.equals(mimeType) && name.startsWith("xl/worksheets/")
                        && name.endsWith(".xml");
                if (entry.isDirectory() || !wanted) continue;
                long maxEntry = Math.min(MAX_CONTAINER_ENTRY_SIZE, MAX_CONTAINER_TOTAL_SIZE - total);
                byte[] bytes = readBounded(zip, maxEntry);
                total += bytes.length;
                XMLInputFactory factory = XMLInputFactory.newFactory();
                factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
                factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
                factory.setXMLResolver((publicId, systemId, baseUri, namespace) -> {
                    throw new XMLStreamException("External XML entities are not allowed");
                });
                XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
                try {
                    while (reader.hasNext()) {
                        int event = reader.next();
                        if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                            appendBounded(text, reader.getText());
                        } else if (event == XMLStreamConstants.END_ELEMENT && ("p".equals(reader.getLocalName())
                                || "row".equals(reader.getLocalName()))) {
                            appendBounded(text, "\n");
                        }
                    }
                } finally {
                    reader.close();
                }
            }
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | XMLStreamException | RuntimeException error) {
            SuperAgentException failure = new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Document attachment could not be read");
            failure.initCause(error);
            throw failure;
        }
        return text.toString();
    }

    private static byte[] readBounded(InputStream input, long maximum) throws IOException {
        if (maximum < 0) throw containerFailure("uncompressed size limit exceeded");
        var output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > maximum) throw containerFailure("uncompressed size limit exceeded");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static void appendBounded(StringBuilder target, String value) {
        int remaining = MAX_CHARACTERS - target.length();
        if (remaining <= 0) return;
        target.append(value, 0, Math.min(remaining, value.length()));
    }

    private static SuperAgentException containerFailure(String reason) {
        return new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                "Document attachment rejected: " + reason);
    }

    private static final class BoundedWriter extends Writer {
        private final StringBuilder text = new StringBuilder();
        private final int maximum;

        private BoundedWriter(int maximum) { this.maximum = maximum; }

        @Override
        public void write(char[] buffer, int offset, int length) throws IOException {
            int remaining = maximum - text.length();
            if (remaining <= 0) return;
            text.append(buffer, offset, Math.min(remaining, length));
        }

        @Override
        public void flush() { }

        @Override
        public void close() { }

        @Override
        public String toString() { return text.toString(); }
    }
}
