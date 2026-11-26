package top.keiskei.superagent.sdk.core;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.JarURLConnection;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SkillProvider implements AutoCloseable {
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_REFERENCE_FILES = 32;
    private static final int MAX_REFERENCE_BYTES = 256 * 1024;
    private static final Set<String> TEXT_REFERENCE_EXTENSIONS = Set.of(
            ".md", ".markdown", ".txt", ".json", ".yaml", ".yml", ".xml", ".csv");
    private static final Set<String> FRONTMATTER_FIELDS = Set.of("name", "description", "allowed-tools");
    private static final Pattern TOOL_PATTERN = Pattern.compile("[A-Za-z0-9_.:*/-]+");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}[ \\t]+(.*)$");
    private static final Pattern SETEXT_HEADING = Pattern.compile("^ {0,3}(?:=+|-+)[ \\t]*$");
    private static final Pattern LINK_DEFINITION = Pattern.compile("(?m)^ {0,3}\\[[^]\\r\\n]+\\]:[ \\t]*([^\\r\\n]*)");
    private static final Pattern FILE_NAME = Pattern.compile("[^/\\\\\\s]+\\.[A-Za-z0-9]{1,12}");
    private static final Pattern URI_SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:.*");
    private static final Pattern WINDOWS_DRIVE = Pattern.compile("^[A-Za-z]:[\\\\/].*");
    private static final Pattern WINDOWS_DRIVE_PATH = Pattern.compile("^[A-Za-z]:.*");
    private static final Pattern ENCODED_TRAVERSAL = Pattern.compile("(?i)%(?:25)*(?:2e|2f|5c)");

    private final ClassLoader classLoader;
    private final Map<String, ConfigSnapshot> configs;
    private Map<String, Metadata> definitionsByKey;
    private boolean closed;

    public SkillProvider(ClassLoader classLoader, Map<String, SdkConfig.SkillConfig> configs) {
        ClassLoader fallback = Thread.currentThread().getContextClassLoader();
        this.classLoader = classLoader != null ? classLoader : fallback != null ? fallback : ClassLoader.getSystemClassLoader();
        if (configs == null) throw invalid("Skill configuration is invalid");
        Map<String, ConfigSnapshot> snapshots = new TreeMap<>();
        for (Map.Entry<String, SdkConfig.SkillConfig> entry : configs.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                throw invalid("Skill configuration is invalid");
            }
            SdkConfig.SkillConfig config = entry.getValue();
            snapshots.put(entry.getKey(), new ConfigSnapshot(entry.getKey(), config.getPath(), config.isEnabled(),
                    copyAllowedTools(config.getAllowedTools())));
        }
        this.configs = Collections.unmodifiableMap(new LinkedHashMap<>(snapshots));
    }

    public synchronized List<SkillDefinition> listEnabled() {
        ensureOpen();
        return metadata().values().stream()
                .map(Metadata::definition)
                .sorted(Comparator.comparing(SkillDefinition::name))
                .toList();
    }

    public synchronized Optional<LoadedSkill> load(String name) {
        ensureOpen();
        ParsedSkill parsed = select(name);
        if (parsed == null) return Optional.empty();
        List<String> referencePaths = referencePaths(parsed.body(), parsed.source());
        return Optional.of(new LoadedSkill(parsed.definition(), parsed.body(), List.of(), referencePaths));
    }

    public synchronized Optional<SkillReference> loadReference(String name, String path) {
        ensureOpen();
        if (path == null || path.isBlank()) {
            throw new SuperAgentException(ErrorCode.TOOL_ARGUMENT_INVALID, "Skill reference path is required");
        }
        ParsedSkill parsed = select(name);
        if (parsed == null || !referencePaths(parsed.body(), parsed.source()).contains(path)) return Optional.empty();
        byte[] bytes = readReference(path, parsed.source());
        if (bytes == null) return Optional.empty();
        if (bytes.length > MAX_REFERENCE_BYTES) throw invalid("Skill reference exceeds 256 KiB");
        return Optional.of(new SkillReference(path, decodeReferenceContent(bytes), hash(bytes)));
    }

    private ParsedSkill select(String name) {
        if (name == null || name.isBlank()) {
            throw new SuperAgentException(ErrorCode.TOOL_ARGUMENT_INVALID, "Skill name is required");
        }
        Metadata selected = metadata().values().stream()
                .filter(item -> item.definition().name().equals(name))
                .findFirst()
                .orElse(null);
        if (selected == null) selected = metadata().get(name);
        if (selected == null) return null;

        final ParsedSkill parsed;
        try {
            parsed = read(configs.get(selected.key()));
        } catch (SourceUnavailableException error) {
            throw notFound();
        }
        if (!parsed.definition().name().equals(selected.definition().name()) && !name.equals(selected.key())) {
            return null;
        }
        return parsed;
    }

    public synchronized Map<String, String> loadingStatus() {
        ensureOpen();
        Map<String, String> statuses = new TreeMap<>();
        configs.forEach((key, config) -> {
            if (!config.enabled()) {
                statuses.put(key, "disabled");
                return;
            }
            try {
                readMetadata(config);
                statuses.put(key, "loaded");
            } catch (SuperAgentException error) {
                statuses.put(key, "failed:" + error.getCode().name());
            } catch (RuntimeException error) {
                statuses.put(key, "failed:INTERNAL_ERROR");
            }
        });
        return Collections.unmodifiableMap(statuses);
    }

    @Override
    public synchronized void close() {
        closed = true;
        definitionsByKey = null;
    }

    private Map<String, Metadata> metadata() {
        if (definitionsByKey != null) return definitionsByKey;
        Map<String, Metadata> loaded = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (ConfigSnapshot config : configs.values()) {
            if (!config.enabled()) continue;
            SkillDefinition definition = readMetadata(config);
            if (!names.add(definition.name())) {
                throw invalid("Skill names must be unique");
            }
            loaded.put(config.key(), new Metadata(config.key(), definition));
        }
        definitionsByKey = Collections.unmodifiableMap(loaded);
        return definitionsByKey;
    }

    private ParsedSkill read(ConfigSnapshot config) {
        Source source = resolveSource(config.path());
        byte[] bytes = readSource(source);
        return parse(source, bytes, config);
    }

    private SkillDefinition readMetadata(ConfigSnapshot config) {
        Source source = resolveSource(config.path());
        byte[] bytes = readSource(source);
        ByteRange frontmatter = frontmatterRange(bytes);
        if (frontmatter == null) return parse(source, bytes, config).definition();
        Frontmatter metadata = parseFrontmatter(decode(ByteBuffer.wrap(bytes,
                frontmatter.start(), frontmatter.length())));
        return definition(source, config, metadata, true, null, bytes);
    }

    private Source resolveSource(String reference) {
        if (reference == null || reference.isBlank()) throw invalid("Skill configuration is invalid");
        if (reference.startsWith("classpath:")) return classpathSource(reference);
        if (reference.startsWith("file:")) return fileSource(filePath(reference.substring("file:".length())));
        throw invalid("Skill paths must use classpath: or file:");
    }

    private Source classpathSource(String reference) {
        String resource = reference.substring("classpath:".length());
        String root = validateClasspathResource(resource);
        final URL url;
        try {
            url = classLoader.getResource(resource);
        } catch (RuntimeException error) {
            throw invalid("Skill configuration is invalid");
        }
        if (url == null) throw unavailable();
        if ("file".equalsIgnoreCase(url.getProtocol())) {
            if (url.getAuthority() != null && !url.getAuthority().isBlank()) {
                throw invalid("Skill configuration is invalid");
            }
            try {
                Source file = fileSource(Path.of(url.toURI()));
                return new Source(reference, url, file.file(), file.root(), root);
            } catch (URISyntaxException | IllegalArgumentException error) {
                throw invalid("Skill configuration is invalid");
            }
        }
        if (!"jar".equalsIgnoreCase(url.getProtocol())) throw invalid("Skill configuration is invalid");
        try {
            URLConnection connection = url.openConnection();
            connection.setUseCaches(false);
            if (!(connection instanceof JarURLConnection jar)
                    || !"file".equalsIgnoreCase(jar.getJarFileURL().getProtocol())) {
                throw invalid("Skill configuration is invalid");
            }
        } catch (IOException | RuntimeException error) {
            throw invalid("Skill configuration is invalid");
        }
        return new Source(reference, url, null, null, root);
    }

    private static String validateClasspathResource(String resource) {
        if (resource.isEmpty() || resource.startsWith("/") || resource.contains("\\") || resource.indexOf('\0') >= 0
                || ENCODED_TRAVERSAL.matcher(resource).find()) {
            throw invalid("Skill configuration is invalid");
        }
        String[] segments = resource.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw invalid("Skill configuration is invalid");
            }
        }
        if (!"SKILL.md".equals(segments[segments.length - 1])) throw invalid("Skill configuration is invalid");
        int slash = resource.lastIndexOf('/');
        return slash < 0 ? "" : resource.substring(0, slash);
    }

    private static Path filePath(String raw) {
        if (raw.isBlank() || raw.indexOf('\0') >= 0) throw invalid("Skill configuration is invalid");
        try {
            if (WINDOWS_DRIVE.matcher(raw).matches()) return Path.of(raw);
            if (raw.startsWith("///")) {
                URI uri = new URI("file:" + raw);
                if (uri.isOpaque() || uri.getAuthority() != null || uri.getQuery() != null || uri.getFragment() != null) {
                    throw invalid("Skill configuration is invalid");
                }
                return Path.of(uri);
            }
            if (raw.startsWith("//")) {
                URI uri = new URI(raw);
                if (uri.getAuthority() != null || uri.getQuery() != null || uri.getFragment() != null) {
                    throw invalid("Skill configuration is invalid");
                }
                return Path.of(uri);
            }
            try {
                URI uri = new URI(raw);
                if (uri.isAbsolute()) {
                    if (!"file".equalsIgnoreCase(uri.getScheme()) || uri.isOpaque() || uri.getAuthority() != null
                            || uri.getQuery() != null || uri.getFragment() != null) {
                        throw invalid("Skill configuration is invalid");
                    }
                    return Path.of(uri);
                }
            } catch (URISyntaxException ignored) {
                // Plain file paths may contain spaces or Windows separators.
            }
            return Path.of(raw);
        } catch (URISyntaxException | IllegalArgumentException error) {
            throw invalid("Skill configuration is invalid");
        }
    }

    private Source fileSource(Path configured) {
        try {
            Path absolute = configured.toAbsolutePath().normalize();
            if (absolute.getFileName() == null || !"SKILL.md".equals(absolute.getFileName().toString())
                    || absolute.getParent() == null) {
                throw invalid("Skill configuration is invalid");
            }
            Path root = absolute.getParent().toRealPath();
            Path file = absolute.toRealPath();
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !file.equals(root.resolve("SKILL.md"))) {
                throw invalid("Skill configuration is invalid");
            }
            return new Source(file.toUri().toString(), null, file, root, null);
        } catch (IOException | InvalidPathException | SecurityException error) {
            throw unavailable();
        }
    }

    private byte[] readSource(Source source) {
        try (InputStream input = source.file() != null
                ? Files.newInputStream(source.file(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                : openResource(source.url())) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) throw invalid("Skill file exceeds 1 MiB");
            return bytes;
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw unavailable();
        }
    }

    private static InputStream openResource(URL url) throws IOException {
        URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        return connection.getInputStream();
    }

    private ParsedSkill parse(Source source, byte[] bytes, ConfigSnapshot config) {
        String text = decode(bytes);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        DocumentParts parts = splitDocument(text);
        Frontmatter frontmatter = parts.frontmatter() == null
                ? new Frontmatter(null, null, List.of(), false)
                : parseFrontmatter(parts.frontmatter());
        return new ParsedSkill(source, definition(source, config, frontmatter,
                parts.frontmatter() != null, parts.body(), bytes), parts.body());
    }

    private SkillDefinition definition(Source source, ConfigSnapshot config, Frontmatter frontmatter,
                                       boolean hasFrontmatter, String body, byte[] bytes) {
        String name = hasFrontmatter ? frontmatter.name() : config.key();
        String description = hasFrontmatter ? frontmatter.description() : firstHeading(body);
        if (name == null || name.isBlank() || description == null || description.isBlank()) {
            throw invalid("Skill name and description are required");
        }
        name = name.strip();
        description = description.strip();
        List<String> allowedTools = frontmatter.allowedToolsPresent()
                ? intersectTools(frontmatter.allowedTools(), config.allowedTools())
                : config.allowedTools();
        return new SkillDefinition(name, description, description, source.path(),
                allowedTools, hash(bytes));
    }

    private static String decode(byte[] bytes) {
        return decode(ByteBuffer.wrap(bytes));
    }

    private static String decode(ByteBuffer bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(bytes).toString();
        } catch (CharacterCodingException error) {
            throw invalid("Skill file must be UTF-8");
        }
    }

    private static ByteRange frontmatterRange(byte[] bytes) {
        int firstStart = bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB
                && bytes[2] == (byte) 0xBF ? 3 : 0;
        int firstEnd = indexOfLineFeed(bytes, firstStart);
        int firstLineEnd = firstEnd < 0 ? bytes.length : firstEnd;
        if (firstLineEnd > firstStart && bytes[firstLineEnd - 1] == '\r') firstLineEnd--;
        if (!isDelimiter(bytes, firstStart, firstLineEnd)) return null;
        if (firstEnd < 0) throw invalid("Skill frontmatter is invalid");
        int lineStart = firstEnd + 1;
        while (lineStart <= bytes.length) {
            int lineEnd = indexOfLineFeed(bytes, lineStart);
            int contentEnd = lineEnd < 0 ? bytes.length : lineEnd;
            if (contentEnd > lineStart && bytes[contentEnd - 1] == '\r') contentEnd--;
            if (isDelimiter(bytes, lineStart, contentEnd)) {
                return new ByteRange(firstEnd + 1, lineStart - firstEnd - 1);
            }
            if (lineEnd < 0) break;
            lineStart = lineEnd + 1;
        }
        throw invalid("Skill frontmatter is invalid");
    }

    private static int indexOfLineFeed(byte[] bytes, int start) {
        for (int index = start; index < bytes.length; index++) {
            if (bytes[index] == '\n') return index;
        }
        return -1;
    }

    private static boolean isDelimiter(byte[] bytes, int start, int end) {
        if (end - start < 3 || bytes[start] != '-' || bytes[start + 1] != '-' || bytes[start + 2] != '-') return false;
        for (int index = start + 3; index < end; index++) {
            if (bytes[index] != ' ' && bytes[index] != '\t') return false;
        }
        return true;
    }

    private static DocumentParts splitDocument(String text) {
        int firstEnd = text.indexOf('\n');
        String firstLine = firstEnd < 0 ? text : withoutCarriageReturn(text.substring(0, firstEnd));
        if (!isDelimiter(firstLine)) return new DocumentParts(null, text);
        if (firstEnd < 0) throw invalid("Skill frontmatter is invalid");
        int lineStart = firstEnd + 1;
        while (lineStart <= text.length()) {
            int lineEnd = text.indexOf('\n', lineStart);
            String line = lineEnd < 0 ? text.substring(lineStart) : withoutCarriageReturn(text.substring(lineStart, lineEnd));
            if (isDelimiter(line)) {
                String yaml = text.substring(firstEnd + 1, lineStart);
                String body = lineEnd < 0 ? "" : text.substring(lineEnd + 1);
                return new DocumentParts(yaml, body);
            }
            if (lineEnd < 0) break;
            lineStart = lineEnd + 1;
        }
        throw invalid("Skill frontmatter is invalid");
    }

    private static String withoutCarriageReturn(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    private static boolean isDelimiter(String line) {
        return line.matches("---[ \\t]*");
    }

    private Frontmatter parseFrontmatter(String yaml) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setAllowRecursiveKeys(false);
        options.setMaxAliasesForCollections(16);
        options.setNestingDepthLimit(32);
        options.setCodePointLimit(MAX_FILE_BYTES);
        options.setProcessComments(false);
        final Node document;
        try {
            document = new Yaml(options).compose(new StringReader(yaml));
        } catch (RuntimeException error) {
            throw invalid("Skill frontmatter is invalid");
        }
        if (!(document instanceof MappingNode mapping) || !Tag.MAP.equals(document.getTag())) {
            throw invalid("Skill frontmatter is invalid");
        }
        String name = null;
        String description = null;
        List<String> allowedTools = null;
        Set<String> keys = new HashSet<>();
        for (var tuple : mapping.getValue()) {
            if (!(tuple.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag())) {
                throw invalid("Skill frontmatter is invalid");
            }
            String field = key.getValue();
            if (!FRONTMATTER_FIELDS.contains(field) || !keys.add(field)) {
                throw invalid("Skill frontmatter is invalid");
            }
            switch (field) {
                case "name" -> name = scalar(tuple.getValueNode());
                case "description" -> description = scalar(tuple.getValueNode());
                case "allowed-tools" -> allowedTools = allowedTools(tuple.getValueNode());
                default -> throw invalid("Skill frontmatter is invalid");
            }
        }
        return new Frontmatter(name, description, allowedTools == null ? List.of() : allowedTools, allowedTools != null);
    }

    private static String scalar(Node node) {
        if (!(node instanceof ScalarNode scalar) || !Tag.STR.equals(scalar.getTag())) {
            throw invalid("Skill frontmatter is invalid");
        }
        return scalar.getValue();
    }

    private static List<String> allowedTools(Node node) {
        if (!(node instanceof SequenceNode sequence) || !Tag.SEQ.equals(node.getTag())) {
            throw invalid("Skill frontmatter is invalid");
        }
        List<String> result = new ArrayList<>();
        for (Node item : sequence.getValue()) result.add(scalar(item));
        return validateAllowedTools(result);
    }

    private static List<String> copyAllowedTools(List<String> values) {
        if (values == null) throw invalid("Skill configuration is invalid");
        return validateAllowedTools(new ArrayList<>(values));
    }

    private static List<String> validateAllowedTools(List<String> values) {
        Set<String> seen = new HashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank() || !TOOL_PATTERN.matcher(value).matches() || !seen.add(value)) {
                throw invalid("Skill allowed-tools are invalid");
            }
        }
        return List.copyOf(values);
    }

    private static List<String> intersectTools(List<String> declared, List<String> configured) {
        if (configured.isEmpty()) return declared;
        Set<String> result = new LinkedHashSet<>();
        for (String left : declared) {
            for (String right : configured) {
                String overlap = overlap(left, right);
                if (overlap != null) result.add(overlap);
            }
        }
        return List.copyOf(result);
    }

    private static String overlap(String left, String right) {
        if (left.equals(right)) return left;
        String leftPrefix = wildcardPrefix(left);
        String rightPrefix = wildcardPrefix(right);
        if (leftPrefix == null && rightPrefix == null) return null;
        if (leftPrefix != null && rightPrefix != null) {
            if (rightPrefix.startsWith(leftPrefix)) return left;
            if (leftPrefix.startsWith(rightPrefix)) return right;
            return null;
        }
        if (leftPrefix != null && right.startsWith(leftPrefix)) return right;
        if (rightPrefix != null && left.startsWith(rightPrefix)) return left;
        return null;
    }

    private static String wildcardPrefix(String pattern) {
        if (pattern.endsWith(":*") || pattern.endsWith("/*")) return pattern.substring(0, pattern.length() - 1);
        return null;
    }

    private static String firstHeading(String body) {
        String[] lines = body.split("\\R", -1);
        char fence = 0;
        int fenceLength = 0;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            String trimmed = line.stripLeading();
            char marker = trimmed.isEmpty() ? '\0' : trimmed.charAt(0);
            int markerCount = marker == '`' || marker == '~' ? runLength(trimmed, 0, marker) : 0;
            if (fence != 0) {
                if (marker == fence && markerCount >= fenceLength && trimmed.substring(markerCount).isBlank()) {
                    fence = 0;
                }
                continue;
            }
            if (markerCount >= 3) {
                fence = marker;
                fenceLength = markerCount;
                continue;
            }
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                String description = heading.group(1).replaceAll("[ \\t]+#+[ \\t]*$", "").strip();
                if (!description.matches("#+[ \\t]*") && !description.isBlank()) return description;
            }
            if (!line.isBlank() && index + 1 < lines.length && SETEXT_HEADING.matcher(lines[index + 1]).matches()) {
                return line.strip();
            }
        }
        return null;
    }

    private static int runLength(String value, int start, char marker) {
        int count = 0;
        while (start + count < value.length() && value.charAt(start + count) == marker) count++;
        return count;
    }

    private static String hash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder("sha256:");
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Unable to hash skill content");
        }
    }

    private List<String> collectReferences(String body, Source source) {
        List<String> references = new ArrayList<>();
        collectInlineLinks(body, source, references);
        Matcher definitions = LINK_DEFINITION.matcher(body);
        while (definitions.find()) {
            String destination = definitions.group(1).strip();
            if (destination.isEmpty()) destination = nextLine(body, definitions.end()).strip();
            addReference(validateReference(extractDestination(destination), source), references);
        }
        collectBacktickReferences(body, source, references);
        collectBareReferences(body, source, references);
        return references;
    }

    private void collectBareReferences(String body, Source source, List<String> references) {
        Matcher tokens = Pattern.compile("\\S+").matcher(body);
        while (tokens.find()) {
            String value = tokens.group().strip();
            int start = 0;
            int end = value.length();
            while (start < end && "\"'`<".indexOf(value.charAt(start)) >= 0) start++;
            while (end > start && ".,;:!?)]}>\"'".indexOf(value.charAt(end - 1)) >= 0) end--;
            String candidate = value.substring(start, end);
            if (candidate.isEmpty() || candidate.chars().anyMatch(character ->
                    "[]()<>`\"'".indexOf(character) >= 0)) continue;
            if (looksLikeFile(candidate)) addReference(validateReference(candidate, source), references);
        }
    }

    private List<String> referencePaths(String body, Source source) {
        List<String> references = collectReferences(body, source);
        if (references.size() > MAX_REFERENCE_FILES) {
            throw invalid("Skill has too many references");
        }
        return List.copyOf(references);
    }

    private byte[] readReference(String reference, Source source) {
        if (source.file() != null) {
            Path candidate = source.root().resolve(reference);
            final Path file;
            try {
                file = candidate.toRealPath();
                if (!file.startsWith(source.root()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw invalid("Skill file reference escapes its root");
                }
            } catch (NoSuchFileException missing) {
                return null;
            } catch (IOException | SecurityException error) {
                throw invalid("Skill file reference escapes its root");
            }
            try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                return input.readNBytes(MAX_REFERENCE_BYTES + 1);
            } catch (IOException | SecurityException error) {
                throw invalid("Skill reference is unavailable");
            }
        }

        String resource = source.classpathRoot().isEmpty()
                ? reference : source.classpathRoot() + "/" + reference;
        final URL url;
        try {
            url = classLoader.getResource(resource);
        } catch (RuntimeException error) {
            throw invalid("Skill configuration is invalid");
        }
        if (url == null) return null;
        try {
            URLConnection connection = url.openConnection();
            connection.setUseCaches(false);
            if (!"jar".equalsIgnoreCase(url.getProtocol()) || !(connection instanceof JarURLConnection jar)
                    || !"file".equalsIgnoreCase(jar.getJarFileURL().getProtocol())
                    || !sameJar(source.url(), jar)) {
                throw invalid("Skill file reference escapes its root");
            }
            try (InputStream input = connection.getInputStream()) {
                return input.readNBytes(MAX_REFERENCE_BYTES + 1);
            }
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("Skill reference is unavailable");
        }
    }

    private static boolean sameJar(URL source, JarURLConnection reference) throws IOException {
        URLConnection sourceConnection = source.openConnection();
        sourceConnection.setUseCaches(false);
        return sourceConnection instanceof JarURLConnection jar
                && jar.getJarFileURL().equals(reference.getJarFileURL());
    }

    private static String decodeReferenceContent(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw invalid("Skill reference must be UTF-8");
        }
    }

    private static void addReference(String reference, List<String> references) {
        if (reference != null && !references.contains(reference)) references.add(reference);
    }

    private static String nextLine(String body, int start) {
        if (start >= body.length()) return "";
        int lineStart = body.charAt(start) == '\r' && start + 1 < body.length() && body.charAt(start + 1) == '\n'
                ? start + 2 : body.charAt(start) == '\n' ? start + 1 : start;
        int lineEnd = body.indexOf('\n', lineStart);
        return withoutCarriageReturn(lineEnd < 0 ? body.substring(lineStart) : body.substring(lineStart, lineEnd));
    }

    private void collectInlineLinks(String body, Source source, List<String> references) {
        for (int index = 0; index < body.length(); index++) {
            if (body.charAt(index) != '[' || isEscaped(body, index)) continue;
            int labelEnd = closingBracket(body, index);
            if (labelEnd < 0 || labelEnd + 1 >= body.length() || body.charAt(labelEnd + 1) != '(') continue;
            int linkEnd = closingParenthesis(body, labelEnd + 1);
            if (linkEnd < 0) continue;
            addReference(validateReference(extractDestination(body.substring(labelEnd + 2, linkEnd).strip()), source), references);
            index = linkEnd;
        }
    }

    private static int closingBracket(String body, int start) {
        int depth = 1;
        for (int index = start + 1; index < body.length(); index++) {
            if (isEscaped(body, index)) continue;
            if (body.charAt(index) == '[') depth++;
            if (body.charAt(index) == ']' && --depth == 0) return index;
        }
        return -1;
    }

    private static int closingParenthesis(String body, int start) {
        int depth = 1;
        boolean angle = false;
        for (int index = start + 1; index < body.length(); index++) {
            if (isEscaped(body, index)) continue;
            char current = body.charAt(index);
            if (angle) {
                if (current == '>') angle = false;
                continue;
            }
            if (current == '<') angle = true;
            else if (current == '(') depth++;
            else if (current == ')' && --depth == 0) return index;
        }
        return -1;
    }

    private static String extractDestination(String value) {
        if (value.isEmpty()) return null;
        int index = 0;
        if (value.charAt(0) == '<') {
            int end = 1;
            while (end < value.length()) {
                if (value.charAt(end) == '>' && !isEscaped(value, end)) return value.substring(1, end);
                end++;
            }
            return null;
        }
        int depth = 0;
        while (index < value.length()) {
            char current = value.charAt(index);
            if (Character.isWhitespace(current) && depth == 0) break;
            if (isEscaped(value, index)) {
                index += 2;
                continue;
            }
            if (current == '(') depth++;
            if (current == ')' && depth > 0) depth--;
            index++;
        }
        return value.substring(0, index);
    }

    private void collectBacktickReferences(String body, Source source, List<String> references) {
        int index = 0;
        while (index < body.length()) {
            if (body.charAt(index) != '`') {
                index++;
                continue;
            }
            int length = runLength(body, index, '`');
            String delimiter = "`".repeat(length);
            int end = body.indexOf(delimiter, index + length);
            if (end < 0) {
                index += length;
                continue;
            }
            String value = body.substring(index + length, end).strip();
            if (!value.isEmpty() && !value.contains("\n") && !value.contains("\r") && looksLikeFile(value)) {
                addReference(validateReference(value, source), references);
            }
            index = end + length;
        }
    }

    private static boolean looksLikeFile(String value) {
        if (value.startsWith("#") || value.startsWith("//")) return false;
        if (value.toLowerCase(Locale.ROOT).startsWith("file:")) return true;
        if (WINDOWS_DRIVE_PATH.matcher(value).matches() || ENCODED_TRAVERSAL.matcher(value).find()) return true;
        if (URI_SCHEME.matcher(value).matches()) return false;
        return value.equals(".") || value.equals("..") || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || FILE_NAME.matcher(value).matches();
    }

    private String validateReference(String target, Source source) {
        if (target == null) return null;
        String value = target.strip();
        if (value.isEmpty() || value.startsWith("#") || value.startsWith("//")) return null;
        if (WINDOWS_DRIVE_PATH.matcher(value).matches() || value.startsWith("\\") || value.startsWith("/")
                || value.startsWith("~")) {
            throw invalid("Skill file reference escapes its root");
        }
        if (URI_SCHEME.matcher(value).matches()) {
            if (value.toLowerCase(Locale.ROOT).startsWith("file:")) {
                throw invalid("Skill file reference escapes its root");
            }
            return null;
        }
        int suffix = value.length();
        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        if (query >= 0) suffix = Math.min(suffix, query);
        if (fragment >= 0) suffix = Math.min(suffix, fragment);
        String path = decodeReference(value.substring(0, suffix));
        if (path.isEmpty() || path.equals(".")) return null;
        if (WINDOWS_DRIVE.matcher(path).matches() || path.startsWith("\\") || path.startsWith("/")
                || path.startsWith("~") || path.indexOf(':') >= 0 || containsControl(path)) {
            throw invalid("Skill file reference escapes its root");
        }
        if (URI_SCHEME.matcher(path).matches()) throw invalid("Skill file reference escapes its root");
        path = path.replace('\\', '/');
        int rootDepth = rootDepth(source.root() != null ? source.root().toString() : source.classpathRoot());
        int depth = rootDepth;
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (depth <= rootDepth) throw invalid("Skill file reference escapes its root");
                depth--;
            } else {
                depth++;
            }
        }
        if (source.root() != null) validateFileReference(source.root(), path);
        String normalized = normalizeReference(path);
        return isTextReference(normalized) ? normalized : null;
    }

    private static String normalizeReference(String path) {
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (!segments.isEmpty()) segments.remove(segments.size() - 1);
                continue;
            }
            segments.add(segment);
        }
        return String.join("/", segments);
    }

    private static boolean isTextReference(String path) {
        if (path.isEmpty() || "SKILL.md".equals(path)) return false;
        int dot = path.lastIndexOf('.');
        return dot >= 0 && TEXT_REFERENCE_EXTENSIONS.contains(path.substring(dot).toLowerCase(Locale.ROOT));
    }

    private static int rootDepth(String root) {
        if (root == null || root.isEmpty()) return 0;
        int depth = 0;
        for (String segment : root.replace('\\', '/').split("/")) {
            if (!segment.isEmpty()) depth++;
        }
        return depth;
    }

    private static String decodeReference(String value) {
        String current = value;
        for (int pass = 0; pass < 3; pass++) {
            if (!hasPercentEscape(current)) {
                if (pass == 0 && current.indexOf('%') >= 0) {
                    throw invalid("Skill file reference is invalid");
                }
                break;
            }
            try {
                current = URLDecoder.decode(current, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException error) {
                throw invalid("Skill file reference is invalid");
            }
        }
        if (ENCODED_TRAVERSAL.matcher(current).find()) throw invalid("Skill file reference escapes its root");
        return current;
    }

    private static boolean hasPercentEscape(String value) {
        for (int index = 0; index < value.length(); index++) {
            if (value.charAt(index) != '%') continue;
            if (index + 2 >= value.length() || !isHex(value.charAt(index + 1)) || !isHex(value.charAt(index + 2))) return false;
            index += 2;
        }
        return value.indexOf('%') >= 0;
    }

    private static boolean isHex(char value) {
        return value >= '0' && value <= '9' || value >= 'a' && value <= 'f' || value >= 'A' && value <= 'F';
    }

    private static boolean containsControl(String value) {
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) return true;
        }
        return false;
    }

    private static void validateFileReference(Path root, String relative) {
        if (!root.resolve(relative).normalize().startsWith(root)) throw invalid("Skill file reference escapes its root");
        Path current = root;
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                current = current.getParent();
                if (current == null || !current.startsWith(root)) {
                    throw invalid("Skill file reference escapes its root");
                }
                continue;
            }
            Path candidate = current.resolve(segment);
            try {
                Files.readAttributes(candidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                current = candidate;
                continue;
            } catch (IOException | SecurityException error) {
                throw invalid("Skill file reference escapes its root");
            }
            try {
                current = candidate.toRealPath();
                if (!current.startsWith(root)) throw invalid("Skill file reference escapes its root");
            } catch (IOException | SecurityException error) {
                throw invalid("Skill file reference escapes its root");
            }
        }
    }

    private static boolean isEscaped(String value, int index) {
        int backslashes = 0;
        while (index - backslashes - 1 >= 0 && value.charAt(index - backslashes - 1) == '\\') backslashes++;
        return backslashes % 2 == 1;
    }

    private void ensureOpen() {
        if (closed) throw invalid("Skill provider is closed");
    }

    private static SuperAgentException notFound() {
        return new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Skill not found");
    }

    private static SourceUnavailableException unavailable() {
        return new SourceUnavailableException();
    }

    private static SuperAgentException invalid(String message) {
        return new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }

    private record ConfigSnapshot(String key, String path, boolean enabled, List<String> allowedTools) { }

    private record Metadata(String key, SkillDefinition definition) { }

    private record Source(String path, URL url, Path file, Path root, String classpathRoot) { }

    private record ParsedSkill(Source source, SkillDefinition definition, String body) { }

    private record DocumentParts(String frontmatter, String body) { }

    private record ByteRange(int start, int length) { }

    private record Frontmatter(String name, String description, List<String> allowedTools, boolean allowedToolsPresent) { }

    private static final class SourceUnavailableException extends SuperAgentException {
        private static final long serialVersionUID = 1L;

        private SourceUnavailableException() {
            super(ErrorCode.CONFIG_SCHEMA_INVALID, "Skill source is unavailable");
        }
    }
}
