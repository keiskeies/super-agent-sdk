package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class BinaryContentValidationTest {
    private static final String DOCX_MIME =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nS8AAAAASUVORK5CYII=");

    private final InMemoryBinaryStore store = new InMemoryBinaryStore();

    @Test
    void acceptsSupportedSafeFormatsAndUsesBytesRatherThanFilenameExtensions() throws Exception {
        Map<String, byte[]> safeContent = new LinkedHashMap<>();
        safeContent.put("image/png", PNG);
        safeContent.put("image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
                (byte) 0xFF, (byte) 0xD9});
        safeContent.put("image/gif", "GIF89aGIF89a".getBytes(StandardCharsets.US_ASCII));
        safeContent.put("image/webp", new byte[] {0x52, 0x49, 0x46, 0x46, 0x04, 0x00, 0x00, 0x00,
                0x57, 0x45, 0x42, 0x50});
        safeContent.put("application/pdf", "%PDF-1.7\n%%EOF\n".getBytes(StandardCharsets.US_ASCII));
        safeContent.put("text/plain", "plain text".getBytes(StandardCharsets.UTF_8));
        safeContent.put("text/csv", "name,value\na,1\n".getBytes(StandardCharsets.UTF_8));
        safeContent.put("application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        safeContent.put(DOCX_MIME, openXml(true));
        safeContent.put(XLSX_MIME, openXml(false));

        int index = 0;
        for (Map.Entry<String, byte[]> entry : safeContent.entrySet()) {
            ArtifactRef artifact = store.saveArtifact("tenant", "session", "run",
                    "untrusted-name-" + index++ + ".html", entry.getKey(), entry.getValue());
            assertThat(artifact.mimeType()).isEqualTo(entry.getKey());
            assertThat(store.artifactContent(artifact.id())).containsExactly(entry.getValue());
        }
    }

    @ParameterizedTest
    @MethodSource("mimeMismatches")
    void rejectsMimeMismatches(String declaredMime, byte[] content) {
        assertRejected(() -> store.saveAttachment("tenant", "session", "file.bin", declaredMime, content));
        assertThat(store.attachments("tenant", "session")).isEmpty();
    }

    static Stream<Arguments> mimeMismatches() {
        return Stream.of(
                Arguments.of("image/jpeg", PNG),
                Arguments.of("image/png", "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII)),
                Arguments.of("application/pdf", "not a pdf".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("application/octet-stream", "plain text".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("text/plain", "{\"actually\":\"json\"}".getBytes(StandardCharsets.UTF_8)),
                Arguments.of(DOCX_MIME, new byte[] {0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0})
        );
    }

    @ParameterizedTest
    @MethodSource("activeContent")
    void rejectsActiveContentEvenWhenDisguisedAsText(String mimeType, byte[] content) {
        assertRejected(() -> store.saveArtifact("tenant", "session", "run", "safe.png", mimeType, content));
    }

    static Stream<Arguments> activeContent() {
        return Stream.of(
                Arguments.of("text/plain", "<!doctype html><html><script>alert(1)</script></html>"
                        .getBytes(StandardCharsets.UTF_8)),
                Arguments.of("text/html", "<html></html>".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("text/plain", "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>"
                        .getBytes(StandardCharsets.UTF_8)),
                Arguments.of("image/svg+xml", "<svg></svg>".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("text/plain", "<?xml version=\"1.0\"?><root/>".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("application/xml", "<root/>".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("text/plain", "alert('xss')".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("application/javascript", "function run() { alert(1); }".getBytes(StandardCharsets.UTF_8)),
                Arguments.of("application/pdf", "%PDF-1.7\n/JavaScript <<>>".getBytes(StandardCharsets.US_ASCII))
        );
    }

    @ParameterizedTest
    @MethodSource("executableAndArchiveContent")
    void rejectsExecutablesAndUnsupportedArchives(byte[] content) {
        assertRejected(() -> store.saveAttachment("tenant", "session", "document.docx", DOCX_MIME, content));
    }

    static Stream<byte[]> executableAndArchiveContent() {
        return Stream.of(
                new byte[] {0x4D, 0x5A, (byte) 0x90, 0x00},
                new byte[] {0x7F, 0x45, 0x4C, 0x46},
                new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE},
                new byte[] {0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0},
                new byte[] {0x1F, (byte) 0x8B, 0x08},
                new byte[] {0x37, 0x7A, (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C},
                new byte[] {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07}
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "../secret.txt", "folder/../../secret.txt", "..\\secret.txt", "/tmp/secret.txt",
            "C:\\temp\\secret.txt", "%2e%2e%2fsecret.txt", "folder/%2E%2E/secret.txt",
            "bad\u0000name.txt", ".", "..", "CON.txt", "trailing."
    })
    void rejectsTraversalAndUnsafeNames(String name) {
        assertRejected(() -> store.saveAttachment("tenant", "session", name, "text/plain",
                "content".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void normalizesBenignDirectoryPrefixesToSafeBasenames() {
        AttachmentRef unix = store.saveAttachment("tenant", "session", "folder/sub/report.txt", "text/plain",
                "content".getBytes(StandardCharsets.UTF_8));
        AttachmentRef windows = store.saveAttachment("tenant", "session", "folder\\report.txt", "text/plain",
                "content".getBytes(StandardCharsets.UTF_8));
        assertThat(unix.name()).isEqualTo("report.txt");
        assertThat(windows.name()).isEqualTo("report.txt");
    }

    @Test
    void enforcesDefaultAttachmentAndArtifactSizeLimits() {
        assertRejected(() -> store.saveAttachment("tenant", "session", "large.txt", "text/plain",
                new byte[10 * 1024 * 1024 + 1]));
        assertRejected(() -> store.saveArtifact("tenant", "session", "run", "large.txt", "text/plain",
                new byte[50 * 1024 * 1024 + 1]));

        AttachmentRef attachment = store.saveAttachment("tenant", "session", "small.txt", "text/plain",
                "small".getBytes(StandardCharsets.UTF_8));
        ArtifactRef artifact = store.saveArtifact("tenant", "session", "run", "small.txt", "text/plain",
                "small".getBytes(StandardCharsets.UTF_8));
        assertThat(Duration.between(attachment.createdAt(), attachment.expiresAt()))
                .isEqualTo(Duration.ofHours(24));
        assertThat(Duration.between(artifact.createdAt(), artifact.expiresAt()))
                .isEqualTo(Duration.ofDays(30));
    }

    @Test
    void rejectsEmptyInvalidUtf8AndMalformedJson() {
        assertRejected(() -> store.saveAttachment("tenant", "session", "empty.txt", "text/plain", new byte[0]));
        assertRejected(() -> store.saveAttachment("tenant", "session", "invalid.txt", "text/plain",
                new byte[] {(byte) 0xC3, 0x28}));
        assertRejected(() -> store.saveAttachment("tenant", "session", "control.txt", "text/plain",
                new byte[] {0x41, 0x00, 0x42}));
        assertRejected(() -> store.saveAttachment("tenant", "session", "invalid.json", "application/json",
                "{\"ok\":true} trailing".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void rejectsDocumentContainersWithMissingPartsOrMacros() throws Exception {
        Map<String, byte[]> missingParts = new LinkedHashMap<>();
        missingParts.put("[Content_Types].xml", contentTypes(true).getBytes(StandardCharsets.UTF_8));
        assertRejected(() -> store.saveAttachment("tenant", "session", "fake.docx", DOCX_MIME,
                zip(missingParts)));

        Map<String, byte[]> macro = openXmlEntries(true);
        macro.put("word/vbaProject.bin", new byte[] {1, 2, 3});
        assertRejected(() -> store.saveAttachment("tenant", "session", "macro.docx", DOCX_MIME, zip(macro)));

        Map<String, byte[]> traversal = openXmlEntries(false);
        traversal.put("../escape.xml", new byte[] {1});
        assertRejected(() -> store.saveAttachment("tenant", "session", "traversal.xlsx", XLSX_MIME, zip(traversal)));
    }

    private static void assertRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        SuperAgentException error = catchThrowableOfType(callable::call, SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
    }

    private static byte[] openXml(boolean docx) throws IOException {
        return zip(openXmlEntries(docx));
    }

    private static Map<String, byte[]> openXmlEntries(boolean docx) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("[Content_Types].xml", contentTypes(docx).getBytes(StandardCharsets.UTF_8));
        entries.put("_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>"
                .getBytes(StandardCharsets.UTF_8));
        entries.put(docx ? "word/document.xml" : "xl/workbook.xml",
                (docx ? "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"/>"
                        : "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"/>")
                        .getBytes(StandardCharsets.UTF_8));
        return entries;
    }

    private static String contentTypes(boolean docx) {
        String part = docx ? "/word/document.xml" : "/xl/workbook.xml";
        String type = docx
                ? "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
                : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml";
        return "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Override PartName=\"" + part + "\" ContentType=\"" + type + "\"/>"
                + "</Types>";
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
