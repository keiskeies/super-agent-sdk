package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.beans.IntrospectionException;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.ParameterizedType;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ConfigLoader {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.-]*)(?::([^}]*))?}");
    private static final int MAX_IMPORT_DEPTH = 16;
    private static final int MAX_IMPORT_FILES = 64;
    private static final int MAX_CONFIG_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TREE_DEPTH = 64;
    private final ObjectMapper yamlMapper;
    private final ObjectMapper jsonMapper;
    private final ClassLoader classLoader;

    public ConfigLoader() {
        this(Thread.currentThread().getContextClassLoader());
    }

    public ConfigLoader(ClassLoader classLoader) {
        YAMLFactory factory = new YAMLFactory();
        factory.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.yamlMapper = new ObjectMapper(factory);
        this.jsonMapper = new ObjectMapper().findAndRegisterModules()
                .setPropertyNamingStrategy(new PropertyNamingStrategies.NamingBase() {
                    @Override
                    public String translate(String propertyName) {
                        return propertyName.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(java.util.Locale.ROOT);
                    }
                })
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.classLoader = classLoader == null ? ClassLoader.getSystemClassLoader() : classLoader;
    }

    public SdkConfig load(Path path) {
        if (path == null) throw invalid("Configuration path is required");
        Path normalized = path.toAbsolutePath().normalize();
        Source source = fileSource(normalized);
        return finish(loadMerged(source, 0, new LinkedHashSet<>(), new LinkedHashMap<>(), new int[]{1}));
    }

    public SdkConfig load(InputStream input) {
        if (input == null) throw invalid("Configuration input is required");
        try {
            byte[] bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
            if (bytes.length > MAX_CONFIG_BYTES) throw invalid("Configuration exceeds 2MB");
            Source source = new Source("<input>", bytes, Path.of("").toAbsolutePath().normalize());
            return finish(loadMerged(source, 0, new LinkedHashSet<>(), new LinkedHashMap<>(), new int[]{1}));
        } catch (IOException error) {
            throw invalid("Unable to read configuration");
        }
    }

    public SdkConfig load(Path path, String profile) {
        if (path == null) throw invalid("Configuration path is required");
        if (profile == null || profile.isBlank()) return load(path);
        String fileName = path.getFileName().toString();
        int extension = fileName.lastIndexOf('.');
        if (extension <= 0) throw invalid("Configuration profile requires a file extension");
        String profileName = fileName.substring(0, extension) + "-" + profile + fileName.substring(extension);
        Path profilePath = path.resolveSibling(profileName);
        return load(path, List.of(profilePath));
    }

    public SdkConfig load(Path path, List<Path> overlays) {
        SdkConfig config = load(path);
        if (overlays == null) return config;
        for (Path overlay : overlays) {
            if (overlay == null) throw invalid("Configuration overlay is required");
            config = overlay(config, (Map<String, Object>) loadMerged(fileSource(overlay.toAbsolutePath().normalize()), 0,
                    new LinkedHashSet<>(), new LinkedHashMap<>(), new int[]{1}));
        }
        return config;
    }

    public SdkConfig load(InputStream input, Map<String, Object> overlay) {
        SdkConfig config = load(input);
        return overlay(config, overlay);
    }

    @SuppressWarnings("unchecked")
    public SdkConfig overlay(SdkConfig base, Map<String, Object> overlay) {
        if (overlay == null) return base;
        Map<String, Object> rawOverlay = stringMap(overlay, "");
        Map<String, Object> normalizedOverlay = (Map<String, Object>) normalize(rawOverlay, "", false);
        validateTree(normalizedOverlay, "", 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        Map<String, Object> lower = base == null ? new LinkedHashMap<>() : toMap(base);
        Map<String, Object> merged = (Map<String, Object>) merge(lower, normalizedOverlay, "");
        return finish(merged);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(SdkConfig config) {
        Map<String, Object> result = jsonMapper.convertValue(config, Map.class);
        result = canonicalize(result);
        removeNulls(result);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> canonicalize(Map<String, Object> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            Object item = value instanceof Map<?, ?> nested ? canonicalize((Map<String, Object>) nested) : value;
            if (item instanceof List<?> list) {
                item = list.stream().map(entry -> entry instanceof Map<?, ?> nested
                        ? canonicalize((Map<String, Object>) nested) : entry).toList();
            }
            result.put(canonicalKey(key), item);
        });
        return result;
    }

    private static String canonicalKey(String key) {
        return switch (key) {
            case "default-mode", "default-level", "default-effect" -> "default";
            case "entry" -> "is-entry";
            default -> key;
        };
    }

    private void removeNulls(Map<String, Object> map) {
        map.entrySet().removeIf(entry -> entry.getValue() == null);
        map.values().forEach(value -> {
            if (value instanceof Map<?, ?> nested) removeNulls((Map<String, Object>) nested);
            if (value instanceof List<?> list) list.forEach(item -> {
                if (item instanceof Map<?, ?> nested) removeNulls((Map<String, Object>) nested);
            });
        });
    }

    private Map<String, Object> loadMerged(Source source, int depth, Set<String> active,
                                           Map<String, Map<String, Object>> cache, int[] fileCount) {
        if (depth > MAX_IMPORT_DEPTH) throw invalid("Configuration import depth exceeds " + MAX_IMPORT_DEPTH);
        String key = source.location() + ":" + hash(source.content());
        if (active.contains(key)) throw invalid("Configuration import cycle at " + source.location());
        Map<String, Object> cached = cache.get(key);
        if (cached != null) return copy(cached);
        if (fileCount[0] >= MAX_IMPORT_FILES) throw invalid("Configuration import count exceeds " + MAX_IMPORT_FILES);
        fileCount[0]++;

        Map<String, Object> document = parse(source);
        List<String> imports = new ArrayList<>(stringList(document.remove("imports"), "imports"));
        Map<String, Object> own;
        if (document.containsKey("super-agent")) {
            if (document.size() != 1) throw invalid("Root configuration may only contain super-agent and imports");
            Object node = document.get("super-agent");
            if (!(node instanceof Map<?, ?> map)) throw invalid("super-agent must be an object");
            own = stringMap(map, "super-agent");
            imports.addAll(stringList(own.remove("imports"), "super-agent.imports"));
        } else {
            own = document;
        }

        active.add(key);
        try {
            Map<String, Object> merged = new LinkedHashMap<>();
            for (String reference : imports) {
                Map<String, Object> imported = loadMerged(resolveImport(reference, source.baseDirectory()), depth + 1,
                        active, cache, fileCount);
                merged = (Map<String, Object>) merge(merged, imported, "");
            }
            merged = (Map<String, Object>) merge(merged, own, "");
            validateTree(merged, "", 0, Collections.newSetFromMap(new IdentityHashMap<>()));
            cache.put(key, copy(merged));
            return merged;
        } finally {
            active.remove(key);
        }
    }

    private SdkConfig finish(Map<String, Object> merged) {
        validateTree(merged, "", 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        return convert(normalize(merged, "", false));
    }

    private Map<String, Object> parse(Source source) {
        try {
            Object value = yamlMapper.readValue(source.content(), Map.class);
            if (!(value instanceof Map<?, ?> map)) throw invalid("Configuration root must be an object");
            Map<String, Object> document = stringMap(map, "");
            validateTree(document, "", 0, Collections.newSetFromMap(new IdentityHashMap<>()));
            return document;
        } catch (IOException error) {
            throw invalid("Invalid YAML configuration at " + source.location());
        }
    }

    private Source resolveImport(String reference, Path baseDirectory) {
        if (reference.isBlank()) throw invalid("Configuration import path is blank");
        if (reference.startsWith("classpath:")) {
            String resource = reference.substring("classpath:".length());
            if (resource.isBlank() || resource.startsWith("/")) throw invalid("Invalid classpath import: " + reference);
            URL url = classLoader.getResource(resource);
            if (url == null) throw invalid("Configuration import not found: " + reference);
            try (InputStream input = url.openStream()) {
                byte[] bytes = readLimited(input);
                Path resourceBase = baseDirectory;
                if ("file".equalsIgnoreCase(url.getProtocol())) {
                    Path parent = Path.of(url.toURI()).getParent();
                    if (parent != null) resourceBase = parent;
                }
                return new Source(reference, bytes, resourceBase);
            } catch (IOException | java.net.URISyntaxException error) {
                throw invalid("Unable to read configuration import: " + reference);
            }
        }
        if (reference.startsWith("file:")) {
            Path path = Path.of(reference.substring("file:".length()));
            if (!path.isAbsolute()) path = baseDirectory.resolve(path);
            return fileSource(path.toAbsolutePath().normalize());
        }
        throw invalid("Configuration imports must use classpath: or file:");
    }

    private Source fileSource(Path path) {
        try {
            if (Files.size(path) > MAX_CONFIG_BYTES) throw invalid("Configuration exceeds 2MB");
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length > MAX_CONFIG_BYTES) throw invalid("Configuration exceeds 2MB");
            Path real = path.toRealPath();
            return new Source(real.toString(), bytes, real.getParent());
        } catch (IOException error) {
            throw invalid("Unable to load configuration: " + path);
        }
    }

    private byte[] readLimited(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
        if (bytes.length > MAX_CONFIG_BYTES) throw invalid("Configuration exceeds 2MB");
        return bytes;
    }

    @SuppressWarnings("unchecked")
    private Object merge(Object lower, Object higher, String path) {
        if (higher instanceof Map<?, ?> map && map.containsKey("$merge")) {
            return mergeDirective(lower, stringMap(map, path), path);
        }
        if (path.startsWith("security.") && higher == null) {
            throw invalid("Security configuration cannot be removed at " + path);
        }
        if (lower != null && isImmutableMcpLaunchField(path)) {
            throw invalid("MCP launch provenance cannot be overridden at " + path);
        }
        if (lower instanceof Map<?, ?> left && higher instanceof Map<?, ?> right) {
            Map<String, Object> result = copy(stringMap(left, path));
            stringMap(right, path).forEach((key, value) -> result.put(key,
                    merge(result.get(key), value, child(path, key))));
            return result;
        }
        if (path.equals("security.permissions.rules")) {
            return appendPermissionRules(lower, higher, path);
        }
        if (path.equals("security.data-policy.deny")) {
            return appendUnique(lower, higher, path);
        }
        if (path.equals("security.network.allow-http") && lower instanceof Boolean left && higher instanceof Boolean right) {
            return left && right;
        }
        if ((path.equals("security.network.deny-private-networks")
                || path.equals("security.approval.forbid-self-approval")
                || path.equals("security.approval.require-separation-of-duties"))
                && lower instanceof Boolean left && higher instanceof Boolean right) {
            return left || right;
        }
        if (path.equals("security.network.redirects") && lower instanceof String left && higher instanceof String right) {
            return redirectRank(left) >= redirectRank(right) ? left : right;
        }
        if (path.equals("security.permissions.default") && lower instanceof String left && higher instanceof String right) {
            return effectRank(left) >= effectRank(right) ? left : right;
        }
        if (path.equals("authorization.default") && lower instanceof String left && higher instanceof String right) {
            return authorizationRank(left) <= authorizationRank(right) ? left : right;
        }
        if ((path.equals("authorization.allow-request-override")
                || path.equals("model-selection.allow-request-override")
                || path.equals("thinking.allow-request-override"))
                && lower instanceof Boolean left && higher instanceof Boolean right) {
            return left && right;
        }
        if (path.equals("security.approval.on-timeout") && lower instanceof String left && higher instanceof String right) {
            return "deny".equals(left) ? left : right;
        }
        if (isAllowList(path) && lower instanceof List<?> left && higher instanceof List<?> right) {
            List<?> normalizedLeft = normalizeAllowList(path, left);
            List<?> normalizedRight = normalizeAllowList(path, right);
            Set<Object> allowed = new LinkedHashSet<>(normalizedLeft);
            if (!allowed.containsAll(normalizedRight)) throw invalid("Allowed set cannot be expanded at " + path);
            return copy(normalizedRight);
        }
        if (isLimit(path) && lower != null && higher != null) {
            if (path.endsWith(".timeout") || path.endsWith("-timeout") || path.endsWith("idempotency-retention")) {
                return duration(higherString(lower, path)).compareTo(duration(higherString(higher, path))) <= 0 ? lower : higher;
            }
            if (lower instanceof Number left && higher instanceof Number right) {
                return left.doubleValue() <= right.doubleValue() ? lower : higher;
            }
        }
        return copy(higher);
    }

    private List<?> normalizeAllowList(String path, List<?> values) {
        if (!path.equals("security.network.allowed-ports")) return values;
        return values.stream().map(value -> {
            if (value instanceof Number number) return number.intValue();
            try {
                return Integer.valueOf(String.valueOf(value));
            } catch (NumberFormatException error) {
                throw invalid("Invalid integer in allowed-ports");
            }
        }).toList();
    }

    private Object mergeDirective(Object lower, Map<String, Object> directive, String path) {
        if (!isMergeableList(path)) throw invalid("$merge is not allowed at " + path);
        if (directive.size() != 2 || !(directive.get("values") instanceof List<?>)
                && !(directive.get("items") instanceof List<?>)) {
            throw invalid("Invalid $merge directive at " + path);
        }
        String mode = String.valueOf(directive.get("$merge"));
        List<?> additions = (List<?>) directive.getOrDefault("values", directive.get("items"));
        List<Object> base = new ArrayList<>();
        if (lower != null) base.addAll((List<Object>) copy(list(lower, path)));
        List<Object> copiedAdditions = (List<Object>) copy(additions);
        List<Object> result = new ArrayList<>(base);
        if ("append".equals(mode)) result.addAll(copiedAdditions);
        else if ("prepend".equals(mode)) result.addAll(0, copiedAdditions);
        else if (!"replace".equals(mode)) throw invalid("Unknown $merge mode at " + path);
        if ("replace".equals(mode)) result = new ArrayList<>(copiedAdditions);
        if (isAllowList(path) && lower instanceof List<?> allowed && !new LinkedHashSet<>(allowed).containsAll(result)) {
            throw invalid("Allowed set cannot be expanded at " + path);
        }
        return result;
    }

    private List<Object> appendPermissionRules(Object lower, Object higher, String path) {
        List<Object> result = lower == null ? new ArrayList<>() : new ArrayList<>(list(lower, path));
        for (Object item : list(higher, path)) {
            if (!(item instanceof Map<?, ?> rule)) {
                result.add(item);
                continue;
            }
            Object match = rule.get("match");
            Object effect = rule.get("effect");
            int index = -1;
            for (int current = 0; current < result.size(); current++) {
                if (result.get(current) instanceof Map<?, ?> existing
                        && CanonicalJson.stringify(jsonMapper, existing.get("match"))
                        .equals(CanonicalJson.stringify(jsonMapper, match))) {
                    index = current;
                    break;
                }
            }
            if (index < 0) {
                result.add(copy(item));
                continue;
            }
            Object existingEffect = ((Map<?, ?>) result.get(index)).get("effect");
            if (!(existingEffect instanceof String left) || !(effect instanceof String right)) {
                throw invalid("Invalid permission effect at " + path);
            }
            if (effectRank(right) < effectRank(left)) {
                throw invalid("Permission rule cannot be relaxed at " + path);
            }
            if (effectRank(right) > effectRank(left)) result.set(index, copy(item));
        }
        return result;
    }

    private List<Object> appendUnique(Object lower, Object higher, String path) {
        List<Object> result = lower == null ? new ArrayList<>() : new ArrayList<>(list(lower, path));
        Set<Object> seen = new LinkedHashSet<>(result);
        for (Object item : list(higher, path)) if (seen.add(item)) result.add(copy(item));
        return result;
    }

    @SuppressWarnings("unchecked")
    private Object normalize(Object value, String path, boolean secretScope) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            stringMap(map, path).forEach((key, item) -> {
                boolean secret = secretScope || key.equals("secret-ref") || key.equals("api-key") || key.equals("credential");
                if (path.startsWith("powers.") && key.equals("params")) {
                    if (result.containsKey("input-schema")) throw invalid("Power cannot contain both params and input-schema");
                    result.put("input-schema", normalize(item, child(path, "input-schema"), false));
                } else {
                    result.put(key, normalize(item, child(path, key), secret));
                }
            });
            return result;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(item -> normalize(item, path, secretScope)).toList();
        }
        if (value instanceof String text) {
            if (secretScope && text.contains("${")) throw invalid("Secret references cannot contain placeholders");
            if (secretScope) return text;
            Matcher matcher = PLACEHOLDER.matcher(text);
            StringBuffer result = new StringBuffer();
            while (matcher.find()) {
                String name = matcher.group(1);
                String replacement = System.getenv(name);
                if (replacement == null) replacement = System.getProperty(name);
                if (replacement == null) replacement = matcher.group(2);
                if (replacement == null) throw invalid("Missing configuration placeholder: " + name);
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(result);
            return result.toString();
        }
        if (value instanceof Boolean bool && (path.endsWith("thinking-levels") || path.endsWith(".options"))) {
            return bool ? "on" : "off";
        }
        return value;
    }

    private Object convertTyped(Object value, java.lang.reflect.Type type) {
        if (type instanceof ParameterizedType parameterized) {
            Class<?> rawType = (Class<?>) parameterized.getRawType();
            if (rawType == Map.class && value instanceof Map<?, ?> map) {
                Map<Object, Object> result = new LinkedHashMap<>();
                map.forEach((key, item) -> result.put(key,
                        convertTyped(item, parameterized.getActualTypeArguments()[1])));
                return result;
            }
            if (rawType == List.class && value instanceof String text) {
                if (text.isEmpty()) return List.of();
                return List.of(convertTyped(text, parameterized.getActualTypeArguments()[0]));
            }
            if (rawType == List.class && value instanceof List<?> list) {
                return list.stream().map(item -> convertTyped(item, parameterized.getActualTypeArguments()[0])).toList();
            }
        }
        Class<?> javaType = type instanceof Class<?> klass ? klass : Object.class;
        if (value instanceof String text && javaType == Integer.class) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException error) {
                throw invalid("Invalid integer configuration value: " + text);
            }
        }
        if (value instanceof String text && javaType == Long.class) {
            try {
                return Long.valueOf(text);
            } catch (NumberFormatException error) {
                throw invalid("Invalid integer configuration value: " + text);
            }
        }
        if (value instanceof Map<?, ?> map && javaType != Map.class && !Map.class.isAssignableFrom(javaType)
                && !Object.class.equals(javaType)) {
            try {
                Object result = javaType.getDeclaredConstructor().newInstance();
                PropertyDescriptor[] descriptors = Introspector.getBeanInfo(javaType).getPropertyDescriptors();
                map.keySet().stream().filter(key -> java.util.Arrays.stream(descriptors)
                        .noneMatch(descriptor -> matchesProperty(descriptor, String.valueOf(key)))).findFirst()
                        .ifPresent(key -> {
                            throw invalid("Unknown configuration field: " + key + " at " + javaType.getSimpleName());
                        });
                for (PropertyDescriptor descriptor : descriptors) {
                    if (descriptor.getWriteMethod() == null) continue;
                    String key = map.keySet().stream().filter(candidate ->
                            matchesProperty(descriptor, String.valueOf(candidate)))
                            .map(String::valueOf).findFirst().orElse(null);
                    if (key == null) continue;
                    Object converted = convertTyped(map.get(key), descriptor.getWriteMethod().getGenericParameterTypes()[0]);
                    descriptor.getWriteMethod().invoke(result, converted);
                }
                return result;
            } catch (ReflectiveOperationException | IntrospectionException error) {
                throw invalid("Invalid configuration structure at " + javaType.getSimpleName());
            }
        }
        return jsonMapper.convertValue(value, javaType);
    }

    private SdkConfig convert(Object value) {
        SdkConfig config = new SdkConfig();
        try {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String property = kebabToCamel(String.valueOf(entry.getKey()));
                if (property.equals("imports") || property.equals("$merge")) {
                    throw invalid("Configuration directive is only allowed during merge: " + entry.getKey());
                }
                PropertyDescriptor propertyDescriptor = null;
                    for (PropertyDescriptor descriptor : Introspector.getBeanInfo(SdkConfig.class).getPropertyDescriptors()) {
                        if (matchesProperty(descriptor, String.valueOf(entry.getKey())) && descriptor.getWriteMethod() != null) {
                            propertyDescriptor = descriptor;
                            break;
                        }
                    }
                    if (propertyDescriptor == null) {
                        throw invalid("Unknown configuration field: " + entry.getKey());
                    }
                    try {
                        Object converted = convertTyped(entry.getValue(), propertyDescriptor.getWriteMethod().getGenericParameterTypes()[0]);
                        propertyDescriptor.getWriteMethod().invoke(config, converted);
                    } catch (SuperAgentException error) {
                        throw error;
                    } catch (Exception error) {
                        throw invalid("Invalid configuration field " + entry.getKey() + ": " + error.getMessage());
                    }
            }
            return config;
        } catch (SuperAgentException error) {
            throw error;
        } catch (IntrospectionException error) {
            throw invalid("Invalid configuration structure: " + error.getMessage());
        } catch (RuntimeException error) {
            throw invalid("Invalid configuration structure: " + error.getMessage());
        }
    }

    private void validateTree(Object value, String path, int depth, Set<Object> active) {
        if (depth > MAX_TREE_DEPTH) throw invalid("Configuration nesting exceeds " + MAX_TREE_DEPTH);
        if (!(value instanceof Map<?, ?> || value instanceof List<?>)) return;
        if (!active.add(value)) throw invalid("Recursive YAML alias at " + path);
        try {
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String)) throw invalid("Configuration keys must be strings at " + path);
                    validateTree(entry.getValue(), child(path, entry.getKey().toString()), depth + 1, active);
                }
            } else {
                List<?> list = (List<?>) value;
                for (int index = 0; index < list.size(); index++) {
                    validateTree(list.get(index), path + "[" + index + "]", depth + 1, active);
                }
            }
        } finally {
            active.remove(value);
        }
    }

    private static boolean isImmutableMcpLaunchField(String path) {
        if (!path.startsWith("mcps.")) return false;
        String field = path.substring(path.lastIndexOf('.') + 1);
        return Set.of("command", "args", "env", "trust", "source", "executable-sha256",
                "working-directory", "package-name", "package-version", "package-digest", "package-path",
                "readable-paths", "writable-paths").contains(field);
    }

    private static boolean isMergeableList(String path) {
        return path.endsWith(".powers") || path.endsWith(".skills") || path.endsWith(".mcps")
                || path.endsWith(".subagents") || path.endsWith(".tools.allow");
    }

    private static boolean isAllowList(String path) {
        return path.endsWith(".tools.allow") || path.endsWith(".allowed-tools")
                || path.equals("security.network.allow-hosts")
                || path.equals("security.network.allow-cidrs") || path.equals("security.network.allowed-ports");
    }

    private static boolean isLimit(String path) {
        return path.endsWith("limits.max-steps") || path.endsWith("limits.max-output-tokens")
                || path.endsWith("limits.timeout") || path.equals("runtime.max-steps")
                || path.equals("runtime.max-parallel-tool-calls") || path.equals("runtime.timeout")
                || path.equals("runtime.context.max-input-tokens") || path.equals("runtime.context.compaction-threshold")
                || path.endsWith("connect-timeout") || path.endsWith("read-timeout")
                || path.endsWith("startup-timeout") || path.endsWith("request-timeout")
                || path.equals("runtime.max-delegation-depth") || path.equals("security.approval.timeout");
    }

    private static int effectRank(String value) {
        return switch (value) {
            case "allow" -> 0;
            case "ask" -> 1;
            case "deny" -> 2;
            default -> throw invalid("Invalid permission effect");
        };
    }

    private static int authorizationRank(String value) {
        return switch (value) {
            case "read-only" -> 0;
            case "controlled" -> 1;
            case "auto-approved" -> 2;
            default -> throw invalid("Invalid authorization mode");
        };
    }

    private static int redirectRank(String value) {
        return switch (value) {
            case "follow" -> 0;
            case "same-origin" -> 1;
            case "deny" -> 2;
            default -> throw invalid("Invalid redirect policy");
        };
    }

    private static java.time.Duration duration(String value) {
        try {
            java.time.Duration duration = Durations.parse(value);
            if (duration.isZero() || duration.isNegative()) throw invalid("Timeout must be positive");
            return duration;
        } catch (RuntimeException error) {
            if (error instanceof SuperAgentException) throw error;
            throw invalid("Invalid duration");
        }
    }

    private static String higherString(Object value, String path) {
        if (!(value instanceof String text)) throw invalid("Expected duration string at " + path);
        return text;
    }

    private static List<String> stringList(Object value, String path) {
        if (value == null) return List.of();
        return list(value, path).stream().map(item -> {
            if (!(item instanceof String text)) throw invalid("Expected string list at " + path);
            return text;
        }).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<?> list(Object value, String path) {
        if (!(value instanceof List<?> list)) throw invalid("Expected list at " + path);
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringMap(Map<?, ?> value, String path) {
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach((key, item) -> {
            if (!(key instanceof String text)) throw invalid("Configuration keys must be strings at " + path);
            result.put(text, item);
        });
        return result;
    }

    @SuppressWarnings("unchecked")
    private static <T> T copy(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put(String.valueOf(key), copy(item)));
            return (T) result;
        }
        if (value instanceof List<?> list) {
            return (T) list.stream().map(ConfigLoader::copy).toList();
        }
        return value;
    }

    private static String hash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder();
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException error) {
            throw invalid("Unable to hash configuration");
        }
    }

    private static boolean matchesProperty(PropertyDescriptor descriptor, String key) {
        return descriptor.getName().equals(kebabToCamel(key))
                || descriptor.getName().equals("entry") && key.equals("is-entry");
    }

    private static String kebabToCamel(String property) {
        Matcher matcher = Pattern.compile("-([a-z])").matcher(property);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(result, matcher.group(1).toUpperCase(java.util.Locale.ROOT));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String child(String path, String key) {
        return path.isEmpty() ? key : path + "." + key;
    }

    private static SuperAgentException invalid(String message) {
        return new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }

    private record Source(String location, byte[] content, Path baseDirectory) { }
}
