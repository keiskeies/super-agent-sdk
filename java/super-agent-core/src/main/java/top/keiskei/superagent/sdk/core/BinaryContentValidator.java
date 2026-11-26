package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Shared, dependency-free (beyond the SDK's existing Jackson core) content validation. */
final class BinaryContentValidator {
    private static final String MIME_PNG = "image/png";
    private static final String MIME_JPEG = "image/jpeg";
    private static final String MIME_GIF = "image/gif";
    private static final String MIME_WEBP = "image/webp";
    private static final String MIME_PDF = "application/pdf";
    private static final String MIME_TEXT = "text/plain";
    private static final String MIME_CSV = "text/csv";
    private static final String MIME_JSON = "application/json";
    private static final String MIME_DOCX =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String MIME_XLSX =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] ZIP_SIGNATURE = {0x50, 0x4B, 0x03, 0x04};
    private static final long MAX_CONTAINER_ENTRIES = 4096;
    private static final long MAX_CONTAINER_ENTRY_SIZE = 64L * 1024 * 1024;
    private static final long MAX_CONTAINER_TOTAL_SIZE = 256L * 1024 * 1024;
    private static final long MAX_COMPRESSION_RATIO = 200;
    private static final long MAX_CONTENT_TYPES_SIZE = 1024 * 1024;

    private static final Set<String> ACTIVE_MIME_TYPES = Set.of(
            "text/html", "application/xhtml+xml", "image/svg+xml", "application/xml", "text/xml",
            "application/javascript", "text/javascript", "application/x-javascript", "text/ecmascript",
            "application/ecmascript", "application/x-sh", "application/x-shellscript",
            "application/x-httpd-php", "application/zip", "application/gzip", "application/x-gzip",
            "application/x-7z-compressed", "application/vnd.rar", "application/x-rar-compressed",
            "application/x-tar", "application/java-archive", "application/x-java-applet",
            "application/x-msdownload", "application/vnd.microsoft.portable-executable",
            "application/x-executable", "application/x-elf", "application/x-mach-binary",
            "application/vnd.android.package-archive", "application/x-msdos-program"
    );

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final ContentScanner contentScanner;

    BinaryContentValidator(ContentScanner contentScanner) {
        this.contentScanner = BinaryStoreSupport.scanner(contentScanner);
    }

    ValidatedContent validate(String name, String mimeType, byte[] content, long maxSize) {
        String safeName = safeBasename(name);
        String declaredMime = normalizeMimeType(mimeType);
        if (content == null) {
            throw BinaryStoreSupport.validation("Binary content must not be null");
        }
        if (content.length == 0) {
            throw BinaryStoreSupport.validation("Binary content must not be empty");
        }
        if (content.length > maxSize) {
            throw BinaryStoreSupport.validation("Binary content exceeds the maximum size of " + maxSize + " bytes");
        }
        if (ACTIVE_MIME_TYPES.contains(declaredMime)) {
            throw BinaryStoreSupport.validation("Active, executable or archive MIME type is not allowed: " + declaredMime);
        }

        byte[] copy = content.clone();
        String detectedMime = detectAndValidate(copy, declaredMime);
        if (!declaredMime.equals(detectedMime)) {
            throw BinaryStoreSupport.validation("Declared MIME type " + declaredMime
                    + " does not match detected content type " + detectedMime);
        }

        try {
            contentScanner.scan(copy.clone(), detectedMime);
        } catch (SuperAgentException error) {
            throw error;
        } catch (RuntimeException error) {
            SuperAgentException failure = BinaryStoreSupport.validation("Content scanner rejected the content");
            failure.initCause(error);
            throw failure;
        }

        return new ValidatedContent(safeName, detectedMime, copy.length, sha256(copy), copy);
    }

    static void verifyStoredContent(byte[] content, long expectedSize, String expectedHash, String kind) {
        if (content == null || content.length != expectedSize || !sha256(content).equals(expectedHash)) {
            throw BinaryStoreSupport.storageFailure("read corrupt " + kind,
                    new IllegalStateException("Stored content does not match its size or SHA-256 metadata"));
        }
    }

    private static String detectAndValidate(byte[] content, String declaredMime) {
        if (startsWith(content, PNG_SIGNATURE)) {
            return requireMime(declaredMime, MIME_PNG);
        }
        if (startsWith(content, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) {
            return requireMime(declaredMime, MIME_JPEG);
        }
        if (startsWith(content, new byte[] {0x47, 0x49, 0x46, 0x38, 0x37, 0x61})
                || startsWith(content, new byte[] {0x47, 0x49, 0x46, 0x38, 0x39, 0x61})) {
            return requireMime(declaredMime, MIME_GIF);
        }
        if (content.length >= 12 && startsWith(content, new byte[] {0x52, 0x49, 0x46, 0x46})
                && startsAt(content, new byte[] {0x57, 0x45, 0x42, 0x50}, 8)) {
            return requireMime(declaredMime, MIME_WEBP);
        }
        if (startsWith(content, new byte[] {0x25, 0x50, 0x44, 0x46, 0x2D})) {
            rejectActivePdf(content);
            return requireMime(declaredMime, MIME_PDF);
        }
        if (startsWith(content, ZIP_SIGNATURE)) {
            if (MIME_DOCX.equals(declaredMime)) {
                validateOpenXmlContainer(content, true);
                return MIME_DOCX;
            }
            if (MIME_XLSX.equals(declaredMime)) {
                validateOpenXmlContainer(content, false);
                return MIME_XLSX;
            }
            throw BinaryStoreSupport.validation("ZIP archives are not supported binary content");
        }
        if (isExecutableOrArchive(content)) {
            throw BinaryStoreSupport.validation("Executable or archive content is not allowed");
        }

        String text = strictUtf8(content);
        if (text == null) {
            throw BinaryStoreSupport.validation("Unsupported binary content or invalid UTF-8 text");
        }
        String leading = stripBom(text).stripLeading();
        String lower = leading.toLowerCase(Locale.ROOT);
        if (containsActiveMarkup(lower) || lower.startsWith("#!") || looksLikeJavaScript(lower)) {
            throw BinaryStoreSupport.validation("Active HTML, SVG, JavaScript or XML content is not allowed");
        }

        if (MIME_JSON.equals(declaredMime)) {
            validateJson(text);
            return MIME_JSON;
        }
        if (leading.startsWith("{") || leading.startsWith("[")) {
            try {
                validateJson(text);
                return MIME_JSON;
            } catch (SuperAgentException ignored) {
                // A non-JSON document may legitimately begin with a brace or bracket.
            }
        }
        if (MIME_TEXT.equals(declaredMime) || MIME_CSV.equals(declaredMime)) {
            return declaredMime;
        }
        throw BinaryStoreSupport.validation("Declared MIME type is not supported for the detected content");
    }

    private static String requireMime(String declaredMime, String detectedMime) {
        if (!declaredMime.equals(detectedMime)) {
            throw BinaryStoreSupport.validation("Declared MIME type " + declaredMime
                    + " does not match detected content type " + detectedMime);
        }
        return detectedMime;
    }

    private static String normalizeMimeType(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            throw BinaryStoreSupport.validation("mimeType must not be blank");
        }
        String value = mimeType.strip().toLowerCase(Locale.ROOT);
        int separator = value.indexOf(';');
        if (separator >= 0) {
            value = value.substring(0, separator).strip();
        }
        if (value.length() > 255 || value.indexOf('/') <= 0 || value.indexOf('/') != value.lastIndexOf('/')
                || value.chars().anyMatch(character -> Character.isISOControl(character)
                || Character.isWhitespace(character) || "\"<>()[]{},".indexOf(character) >= 0)) {
            throw BinaryStoreSupport.validation("mimeType is invalid");
        }
        return value;
    }

    private static String safeBasename(String name) {
        if (name == null || name.isBlank()) {
            throw BinaryStoreSupport.validation("name must not be blank");
        }
        String value = name.strip();
        if (value.length() > 255 || BinaryStoreSupport.containsControl(value)) {
            throw BinaryStoreSupport.validation("name is invalid");
        }

        String inspected = value;
        for (int pass = 0; pass < 2; pass++) {
            String decoded = percentDecode(inspected);
            if (decoded.equals(inspected)) {
                break;
            }
            inspected = decoded;
        }
        if (BinaryStoreSupport.containsControl(inspected)) {
            throw BinaryStoreSupport.validation("name contains an encoded control character");
        }
        String inspectedPath = inspected.replace('\\', '/');
        if (isAbsolutePath(inspectedPath) || hasTraversalSegment(inspectedPath)) {
            throw BinaryStoreSupport.validation("Path traversal is not allowed in attachment names");
        }

        String path = value.replace('\\', '/');
        if (isAbsolutePath(path) || hasTraversalSegment(path)) {
            throw BinaryStoreSupport.validation("Path traversal is not allowed in attachment names");
        }
        int separator = path.lastIndexOf('/');
        String basename = separator < 0 ? path : path.substring(separator + 1);
        if (basename.isBlank() || ".".equals(basename) || "..".equals(basename)
                || basename.endsWith(".") || basename.endsWith(" ")) {
            throw BinaryStoreSupport.validation("name does not contain a safe basename");
        }
        if (basename.chars().anyMatch(character -> "<>:\"|?*".indexOf(character) >= 0)) {
            throw BinaryStoreSupport.validation("name contains unsafe characters");
        }
        String stem = basename;
        int dot = stem.indexOf('.');
        if (dot >= 0) {
            stem = stem.substring(0, dot);
        }
        String upperStem = stem.toUpperCase(Locale.ROOT);
        if (Set.of("CON", "PRN", "AUX", "NUL", "CLOCK$").contains(upperStem)
                || upperStem.matches("COM[1-9]") || upperStem.matches("LPT[1-9]")) {
            throw BinaryStoreSupport.validation("name is a reserved device name");
        }
        return basename;
    }

    private static boolean isAbsolutePath(String path) {
        return path.startsWith("/") || path.length() >= 2
                && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':';
    }

    private static boolean hasTraversalSegment(String path) {
        for (String segment : path.split("/", -1)) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static String percentDecode(String value) {
        StringBuilder decoded = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character != '%' || index + 2 >= value.length()) {
                decoded.append(character);
                continue;
            }
            int high = Character.digit(value.charAt(index + 1), 16);
            int low = Character.digit(value.charAt(index + 2), 16);
            if (high < 0 || low < 0) {
                decoded.append(character);
                continue;
            }
            decoded.append((char) (high * 16 + low));
            index += 2;
        }
        return decoded.toString();
    }

    private static boolean isExecutableOrArchive(byte[] content) {
        return startsWith(content, new byte[] {0x4D, 0x5A})
                || startsWith(content, new byte[] {0x7F, 0x45, 0x4C, 0x46})
                || startsWith(content, new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE})
                || startsWith(content, new byte[] {(byte) 0xFE, (byte) 0xED, (byte) 0xFA, (byte) 0xCE})
                || startsWith(content, new byte[] {(byte) 0xFE, (byte) 0xED, (byte) 0xFA, (byte) 0xCF})
                || startsWith(content, new byte[] {(byte) 0xCE, (byte) 0xFA, (byte) 0xED, (byte) 0xFE})
                || startsWith(content, new byte[] {(byte) 0xCF, (byte) 0xFA, (byte) 0xED, (byte) 0xFE})
                || startsWith(content, new byte[] {0x1F, (byte) 0x8B})
                || startsWith(content, new byte[] {0x42, 0x5A, 0x68})
                || startsWith(content, new byte[] {(byte) 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00})
                || startsWith(content, new byte[] {0x37, 0x7A, (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C})
                || startsWith(content, new byte[] {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07})
                || startsWith(content, new byte[] {0x21, 0x3C, 0x61, 0x72, 0x63, 0x68, 0x3E, 0x0A})
                || startsWith(content, new byte[] {0x4D, 0x53, 0x43, 0x46})
                || startsAt(content, new byte[] {0x75, 0x73, 0x74, 0x61, 0x72}, 257);
    }

    private static String strictUtf8(byte[] content) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
            boolean unsafeControl = text.chars().anyMatch(character -> Character.isISOControl(character)
                    && character != '\t' && character != '\n' && character != '\r');
            return unsafeControl ? null : text;
        } catch (CharacterCodingException error) {
            return null;
        }
    }

    private static boolean containsActiveMarkup(String lowerText) {
        return lowerText.startsWith("<")
                || lowerText.contains("<!doctype html")
                || lowerText.contains("<html")
                || lowerText.contains("<head")
                || lowerText.contains("<body")
                || lowerText.contains("<script")
                || lowerText.contains("<svg")
                || lowerText.contains("<?xml")
                || lowerText.contains("javascript:");
    }

    private static boolean looksLikeJavaScript(String lowerText) {
        return lowerText.startsWith("function ")
                || lowerText.startsWith("function(")
                || lowerText.startsWith("const ")
                || lowerText.startsWith("let ")
                || lowerText.startsWith("var ")
                || lowerText.startsWith("alert(")
                || lowerText.startsWith("document.")
                || lowerText.startsWith("window.")
                || lowerText.startsWith("eval(");
    }

    private static String stripBom(String value) {
        return value.startsWith("\uFEFF") ? value.substring(1) : value;
    }

    private static void validateJson(String text) {
        try {
            JSON_MAPPER.readTree(stripBom(text));
        } catch (JsonProcessingException error) {
            throw BinaryStoreSupport.validation("Content is not valid JSON");
        }
    }

    private static void rejectActivePdf(byte[] content) {
        String[] activeTokens = {"/javascript", "/js", "/launch", "/openaction", "/embeddedfile"};
        for (String token : activeTokens) {
            if (indexOfAsciiIgnoreCase(content, token) >= 0) {
                throw BinaryStoreSupport.validation("Active PDF actions or embedded files are not allowed");
            }
        }
    }

    private static int indexOfAsciiIgnoreCase(byte[] content, String token) {
        byte[] expected = token.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int index = 0; index <= content.length - expected.length; index++) {
            for (int offset = 0; offset < expected.length; offset++) {
                byte actual = content[index + offset];
                if (actual >= 'A' && actual <= 'Z') {
                    actual = (byte) (actual + ('a' - 'A'));
                }
                if (actual != expected[offset]) {
                    continue outer;
                }
            }
            return index;
        }
        return -1;
    }

    private static void validateOpenXmlContainer(byte[] content, boolean docx) {
        String mime = docx ? MIME_DOCX : MIME_XLSX;
        String mainPart = docx ? "word/document.xml" : "xl/workbook.xml";
        String mainContentType = docx
                ? "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
                : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml";
        Set<String> names = new HashSet<>();
        boolean hasContentTypes = false;
        byte[] contentTypes = null;
        long entries = 0;
        long totalSize = 0;

        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_CONTAINER_ENTRIES) {
                    throw BinaryStoreSupport.validation("Document container has too many entries");
                }
                String entryName = entry.getName();
                validateContainerEntryName(entryName);
                if (!names.add(entryName)) {
                    throw BinaryStoreSupport.validation("Document container has duplicate entries");
                }
                String lowerName = entryName.toLowerCase(Locale.ROOT);
                if (lowerName.endsWith("vbaproject.bin") || lowerName.contains("/embeddings/")
                        || hasUnsafeEmbeddedExtension(lowerName)) {
                    throw BinaryStoreSupport.validation("Document container contains active or executable content");
                }

                long entrySize = 0;
                byte[] buffer = new byte[8192];
                ByteArrayOutputStream contentTypesOutput =
                        "[Content_Types].xml".equals(entryName) ? new ByteArrayOutputStream() : null;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entrySize += read;
                    totalSize += read;
                    if (entrySize > MAX_CONTAINER_ENTRY_SIZE || totalSize > MAX_CONTAINER_TOTAL_SIZE) {
                        throw BinaryStoreSupport.validation("Document container exceeds safe expanded-size limits");
                    }
                    if (contentTypesOutput != null) {
                        if (entrySize > MAX_CONTENT_TYPES_SIZE) {
                            throw BinaryStoreSupport.validation("Document content-types part is too large");
                        }
                        contentTypesOutput.write(buffer, 0, read);
                    }
                }
                long compressedSize = entry.getCompressedSize();
                if (entry.getSize() > MAX_CONTAINER_ENTRY_SIZE
                        || compressedSize > 0 && entrySize / compressedSize > MAX_COMPRESSION_RATIO) {
                    throw BinaryStoreSupport.validation("Document container exceeds safe compression limits");
                }
                if (contentTypesOutput != null) {
                    contentTypes = contentTypesOutput.toByteArray();
                    hasContentTypes = true;
                }
                zip.closeEntry();
            }
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException error) {
            SuperAgentException failure = BinaryStoreSupport.validation("Document container is not a valid ZIP file");
            failure.initCause(error);
            throw failure;
        }

        if (!hasContentTypes || !names.contains("[Content_Types].xml")
                || !names.contains("_rels/.rels") || !names.contains(mainPart)) {
            throw BinaryStoreSupport.validation("Content does not have the required " + mime + " container structure");
        }
        String typesText = strictUtf8(contentTypes);
        if (typesText == null || !typesText.contains(mainContentType)
                || typesText.toLowerCase(Locale.ROOT).contains("macroenabled")) {
            throw BinaryStoreSupport.validation("Document container content type does not match its declared MIME type");
        }
    }

    private static void validateContainerEntryName(String name) {
        if (name == null || name.isBlank() || name.startsWith("/") || name.startsWith("\\")
                || name.contains("\\") || BinaryStoreSupport.containsControl(name)
                || name.indexOf(':') >= 0 || hasTraversalSegment(name)) {
            throw BinaryStoreSupport.validation("Document container contains an unsafe entry path");
        }
    }

    private static boolean hasUnsafeEmbeddedExtension(String lowerName) {
        return lowerName.endsWith(".exe") || lowerName.endsWith(".dll") || lowerName.endsWith(".scr")
                || lowerName.endsWith(".com") || lowerName.endsWith(".pif") || lowerName.endsWith(".js")
                || lowerName.endsWith(".vbs") || lowerName.endsWith(".bat") || lowerName.endsWith(".cmd")
                || lowerName.endsWith(".html") || lowerName.endsWith(".htm") || lowerName.endsWith(".svg");
    }

    private static boolean startsWith(byte[] content, byte[] prefix) {
        return startsAt(content, prefix, 0);
    }

    private static boolean startsAt(byte[] content, byte[] prefix, int offset) {
        if (offset < 0 || content.length - offset < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (content[offset + index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "SHA-256 is unavailable");
        }
    }

    record ValidatedContent(String name, String mimeType, long size, String sha256, byte[] content) {
    }
}
