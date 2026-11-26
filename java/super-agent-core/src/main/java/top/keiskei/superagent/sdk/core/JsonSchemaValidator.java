package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates JSON-compatible tool arguments against the schema subset accepted by ConfigCompiler.
 * Validation is side-effect free: defaults are annotations and are never inserted into arguments.
 */
public final class JsonSchemaValidator {
    private static final Set<String> SCHEMA_TYPES = Set.of("object", "array", "string", "number", "integer", "boolean", "null");
    private static final Set<String> SCHEMA_FIELDS = Set.of("$schema", "$id", "title", "description", "type", "required",
            "properties", "additionalProperties", "items", "enum", "const", "format", "default", "examples",
            "minLength", "maxLength", "pattern", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
            "minItems", "maxItems", "uniqueItems", "minProperties", "maxProperties");
    private static final List<String> NON_NEGATIVE_INTEGER_FIELDS = List.of("minLength", "maxLength", "minItems", "maxItems",
            "minProperties", "maxProperties");
    private static final List<String> NUMERIC_FIELDS = List.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum");
    private static final List<String> STRING_ANNOTATIONS = List.of("$schema", "$id", "title", "description", "format");

    private static final int MAX_DEPTH = 64;
    private static final int MAX_CONTAINER_ENTRIES = 10_000;
    private static final int MAX_SCHEMA_NODES = 10_000;
    private static final int MAX_VALUE_NODES = 100_000;
    private static final int MAX_KEY_CODE_POINTS = 1_024;
    private static final int MAX_STRING_CODE_POINTS = 100_000;
    private static final long MAX_TEXT_CODE_POINTS = 2_000_000;
    private static final int MAX_NUMBER_DIGITS = 10_000;
    private static final int MAX_PATTERN_CODE_POINTS = 4_096;
    private static final long MAX_REGEX_CHAR_ACCESSES = 10_000_000;
    private static final long MAX_CANONICAL_CHARS = 16_000_000;
    private static final int MAX_PATH_CHARS = 512;
    private static final int MAX_PATH_KEY_CHARS = 128;

    private static final JsonFactory JSON_FACTORY = new JsonFactory();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern EMAIL_LOCAL = Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]+");
    private static final Pattern DOMAIN_LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    private static final Pattern UUID = Pattern.compile("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern DATE_TIME = Pattern.compile(
            "([0-9]{4}-[0-9]{2}-[0-9]{2})[Tt]([0-9]{2}):([0-9]{2}):([0-9]{2})(\\.[0-9]+)?(?:([Zz])|([+-])([0-9]{2}):([0-9]{2}))");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private JsonSchemaValidator() { }

    /** Validates a tool argument object. A null argument object is validated as JSON null. */
    public static void validate(Map<String, Object> schema, Map<String, Object> arguments) {
        validateValue(schema, arguments);
    }

    /** Validates any JSON-compatible value, including values nested in arrays and objects. */
    public static void validateValue(Map<String, Object> schema, Object value) {
        if (schema == null) {
            throw invalid("$", "schema is required");
        }
        try {
            Schema compiled = new SchemaCompiler().compile(schema);
            JsonValue normalized = new ValueNormalizer(new Budget(MAX_VALUE_NODES)).read(value, "$", 0);
            validate(compiled, normalized, "$");
        } catch (SuperAgentException error) {
            throw error;
        } catch (RuntimeException error) {
            // Malicious Map implementations and concurrent mutation must not leak values or implementation details.
            throw invalid("$", "could not be validated safely");
        }
    }

    private static void validate(Schema schema, JsonValue value, String path) {
        if (!schema.types.isEmpty() && schema.types.stream().noneMatch(type -> matchesType(type, value))) {
            throw invalid(path, "does not match an allowed type");
        }
        if (schema.enumValues != null && schema.enumValues.stream().noneMatch(candidate -> deepEqual(candidate, value))) {
            throw invalid(path, "does not match enum");
        }
        if (schema.hasConst && !deepEqual(schema.constant, value)) {
            throw invalid(path, "does not match const");
        }
        if (value.type == ValueType.STRING) {
            validateString(schema, (String) value.data, path);
        } else if (value.type == ValueType.NUMBER) {
            validateNumber(schema, (BigDecimal) value.data, path);
        } else if (value.type == ValueType.ARRAY) {
            validateArray(schema, value.arrayValues(), path);
        } else if (value.type == ValueType.OBJECT) {
            validateObject(schema, value.objectValues(), path);
        }
    }

    private static boolean matchesType(String type, JsonValue value) {
        return switch (type) {
            case "null" -> value.type == ValueType.NULL;
            case "boolean" -> value.type == ValueType.BOOLEAN;
            case "number" -> value.type == ValueType.NUMBER;
            case "integer" -> value.type == ValueType.NUMBER && ((BigDecimal) value.data).scale() <= 0;
            case "string" -> value.type == ValueType.STRING;
            case "array" -> value.type == ValueType.ARRAY;
            case "object" -> value.type == ValueType.OBJECT;
            default -> false;
        };
    }

    private static void validateString(Schema schema, String value, String path) {
        int length = value.codePointCount(0, value.length());
        if (schema.minLength != null && BigDecimal.valueOf(length).compareTo(schema.minLength) < 0) {
            throw invalid(path, "is shorter than minLength");
        }
        if (schema.maxLength != null && BigDecimal.valueOf(length).compareTo(schema.maxLength) > 0) {
            throw invalid(path, "is longer than maxLength");
        }
        if (schema.pattern != null) {
            try {
                if (!schema.pattern.matcher(new BoundedCharSequence(value)).find()) {
                    throw invalid(path, "does not match pattern");
                }
            } catch (RegexLimitExceeded | StackOverflowError error) {
                throw invalid(path, "pattern matching exceeds the validation limit");
            }
        }
        if (schema.format != null && !validFormat(schema.format, value)) {
            throw invalid(path, "does not match the required format");
        }
    }

    private static void validateNumber(Schema schema, BigDecimal value, String path) {
        if (schema.minimum != null && value.compareTo(schema.minimum) < 0) {
            throw invalid(path, "is below minimum");
        }
        if (schema.maximum != null && value.compareTo(schema.maximum) > 0) {
            throw invalid(path, "is above maximum");
        }
        if (schema.exclusiveMinimum != null && value.compareTo(schema.exclusiveMinimum) <= 0) {
            throw invalid(path, "is not above exclusiveMinimum");
        }
        if (schema.exclusiveMaximum != null && value.compareTo(schema.exclusiveMaximum) >= 0) {
            throw invalid(path, "is not below exclusiveMaximum");
        }
    }

    private static void validateArray(Schema schema, List<JsonValue> values, String path) {
        checkCollectionBound(schema.minItems, schema.maxItems, values.size(), path, "items");
        if (Boolean.TRUE.equals(schema.uniqueItems)) {
            Set<String> canonicalValues = new HashSet<>();
            long canonicalChars = 0;
            for (int index = 0; index < values.size(); index++) {
                String itemPath = path + "[" + index + "]";
                String canonical = canonicalJson(values.get(index), itemPath);
                canonicalChars += canonical.length();
                if (canonicalChars > MAX_CANONICAL_CHARS) {
                    throw invalid(itemPath, "exceeds the canonical JSON limit");
                }
                if (!canonicalValues.add(canonical)) {
                    throw invalid(itemPath, "contains duplicate items");
                }
            }
        }
        if (schema.items != null) {
            for (int index = 0; index < values.size(); index++) {
                validate(schema.items, values.get(index), path + "[" + index + "]");
            }
        }
    }

    private static void validateObject(Schema schema, Map<String, JsonValue> values, String path) {
        checkCollectionBound(schema.minProperties, schema.maxProperties, values.size(), path, "properties");
        for (String required : schema.required) {
            if (!values.containsKey(required)) {
                throw invalid(propertyPath(path, required), "is required");
            }
        }
        for (Map.Entry<String, Schema> property : schema.properties.entrySet()) {
            JsonValue value = values.get(property.getKey());
            if (value != null) {
                validate(property.getValue(), value, propertyPath(path, property.getKey()));
            }
        }
        for (Map.Entry<String, JsonValue> entry : values.entrySet()) {
            if (schema.properties.containsKey(entry.getKey())) {
                continue;
            }
            String propertyPath = propertyPath(path, entry.getKey());
            if (!schema.additionalAllowed) {
                throw invalid(propertyPath, "is not an allowed property");
            }
            if (schema.additionalSchema != null) {
                validate(schema.additionalSchema, entry.getValue(), propertyPath);
            }
        }
    }

    private static void checkCollectionBound(BigDecimal minimum, BigDecimal maximum, int actual, String path, String kind) {
        BigDecimal count = BigDecimal.valueOf(actual);
        if (minimum != null && count.compareTo(minimum) < 0) {
            throw invalid(path, "has too few " + kind);
        }
        if (maximum != null && count.compareTo(maximum) > 0) {
            throw invalid(path, "has too many " + kind);
        }
    }

    private static boolean deepEqual(JsonValue left, JsonValue right) {
        if (left.type != right.type) {
            return false;
        }
        return switch (left.type) {
            case NULL -> true;
            case BOOLEAN, STRING -> left.data.equals(right.data);
            case NUMBER -> ((BigDecimal) left.data).compareTo((BigDecimal) right.data) == 0;
            case ARRAY -> deepEqualArrays(left.arrayValues(), right.arrayValues());
            case OBJECT -> deepEqualObjects(left.objectValues(), right.objectValues());
        };
    }

    private static boolean deepEqualArrays(List<JsonValue> left, List<JsonValue> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int index = 0; index < left.size(); index++) {
            if (!deepEqual(left.get(index), right.get(index))) {
                return false;
            }
        }
        return true;
    }

    private static boolean deepEqualObjects(Map<String, JsonValue> left, Map<String, JsonValue> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (Map.Entry<String, JsonValue> entry : left.entrySet()) {
            JsonValue other = right.get(entry.getKey());
            if (other == null || !deepEqual(entry.getValue(), other)) {
                return false;
            }
        }
        return true;
    }

    private static String canonicalJson(JsonValue value, String path) {
        try (StringWriter writer = new StringWriter(); JsonGenerator generator = JSON_FACTORY.createGenerator(writer)) {
            writeCanonical(generator, value);
            generator.flush();
            return writer.toString();
        } catch (IOException error) {
            throw invalid(path, "could not be canonicalized");
        }
    }

    private static void writeCanonical(JsonGenerator generator, JsonValue value) throws IOException {
        switch (value.type) {
            case NULL -> generator.writeNull();
            case BOOLEAN -> generator.writeBoolean((Boolean) value.data);
            case STRING -> generator.writeString((String) value.data);
            case NUMBER -> generator.writeNumber((BigDecimal) value.data);
            case ARRAY -> {
                generator.writeStartArray();
                for (JsonValue item : value.arrayValues()) {
                    writeCanonical(generator, item);
                }
                generator.writeEndArray();
            }
            case OBJECT -> {
                generator.writeStartObject();
                for (Map.Entry<String, JsonValue> entry : value.objectValues().entrySet()) {
                    generator.writeFieldName(entry.getKey());
                    writeCanonical(generator, entry.getValue());
                }
                generator.writeEndObject();
            }
        }
    }

    private static boolean validFormat(String format, String value) {
        return switch (format) {
            case "email" -> validEmail(value);
            case "uri" -> validUri(value);
            case "uuid" -> UUID.matcher(value).matches();
            case "date" -> validDate(value);
            case "date-time" -> validDateTime(value);
            default -> true;
        };
    }

    private static boolean validEmail(String value) {
        if (value.length() > 254 || value.codePoints().anyMatch(character -> character > 127 || Character.isISOControl(character))) {
            return false;
        }
        int at = value.indexOf('@');
        if (at <= 0 || at != value.lastIndexOf('@') || at > 64 || value.length() - at - 1 > 253) {
            return false;
        }
        String local = value.substring(0, at);
        String domain = value.substring(at + 1);
        if (!EMAIL_LOCAL.matcher(local).matches() || local.startsWith(".") || local.endsWith(".") || local.contains("..")) {
            return false;
        }
        if (domain.isEmpty() || domain.startsWith(".") || domain.endsWith(".") || domain.contains("..")) {
            return false;
        }
        int start = 0;
        while (start <= domain.length()) {
            int dot = domain.indexOf('.', start);
            int end = dot < 0 ? domain.length() : dot;
            if (!DOMAIN_LABEL.matcher(domain.substring(start, end)).matches()) {
                return false;
            }
            if (dot < 0) {
                return true;
            }
            start = end + 1;
        }
        return false;
    }

    private static boolean validUri(String value) {
        if (value.isEmpty() || value.codePoints().anyMatch(character -> character <= 0x20 || character == 0x7f)) {
            return false;
        }
        try {
            return new URI(value).isAbsolute();
        } catch (java.net.URISyntaxException | RuntimeException error) {
            return false;
        }
    }

    private static boolean validDate(String value) {
        if (!DATE.matcher(value).matches()) {
            return false;
        }
        try {
            LocalDate.parse(value);
            return true;
        } catch (DateTimeParseException error) {
            return false;
        }
    }

    private static boolean validDateTime(String value) {
        Matcher matcher = DATE_TIME.matcher(value);
        if (!matcher.matches() || !validDate(matcher.group(1))) {
            return false;
        }
        int hour = Integer.parseInt(matcher.group(2));
        int minute = Integer.parseInt(matcher.group(3));
        int second = Integer.parseInt(matcher.group(4));
        if (hour > 23 || minute > 59 || second > 59) {
            return false;
        }
        if (matcher.group(6) != null) {
            return true;
        }
        return Integer.parseInt(matcher.group(8)) <= 23 && Integer.parseInt(matcher.group(9)) <= 59;
    }

    private static SuperAgentException invalid(String path, String reason) {
        return new SuperAgentException(ErrorCode.TOOL_ARGUMENT_INVALID,
                "Invalid tool argument at " + safePath(path) + ": " + reason);
    }

    private static String safePath(String path) {
        return path.length() <= MAX_PATH_CHARS ? path : path.substring(0, MAX_PATH_CHARS - 3) + "...";
    }

    private static String propertyPath(String path, String key) {
        if (IDENTIFIER.matcher(key).matches()) {
            return path + "." + key;
        }
        String shortened = abbreviate(key, MAX_PATH_KEY_CHARS);
        StringBuilder escaped = new StringBuilder(shortened.length() + 2);
        escaped.append('"');
        shortened.codePoints().forEach(character -> appendEscapedCodePoint(escaped, character));
        escaped.append('"');
        return path + "[" + escaped + "]";
    }

    private static String abbreviate(String value, int maximumCodePoints) {
        if (value.codePointCount(0, value.length()) <= maximumCodePoints) {
            return value;
        }
        int end = 0;
        int count = 0;
        while (end < value.length() && count < maximumCodePoints) {
            end += Character.charCount(value.codePointAt(end));
            count++;
        }
        return value.substring(0, end) + "...";
    }

    private static void appendEscapedCodePoint(StringBuilder output, int character) {
        if (character == '"' || character == '\\') {
            output.append('\\').append((char) character);
        } else if (character == '\b') {
            output.append("\\b");
        } else if (character == '\f') {
            output.append("\\f");
        } else if (character == '\n') {
            output.append("\\n");
        } else if (character == '\r') {
            output.append("\\r");
        } else if (character == '\t') {
            output.append("\\t");
        } else if (Character.isISOControl(character) || character == 0x2028 || character == 0x2029
                || character >= Character.MIN_SURROGATE && character <= Character.MAX_SURROGATE) {
            if (character <= 0xffff) {
                output.append("\\u");
                output.append(HEX[character >>> 12 & 0xf]).append(HEX[character >>> 8 & 0xf])
                        .append(HEX[character >>> 4 & 0xf]).append(HEX[character & 0xf]);
            } else {
                output.appendCodePoint(character);
            }
        } else {
            output.appendCodePoint(character);
        }
    }

    private static final class BoundedCharSequence implements CharSequence {
        private final String value;
        private long remaining;

        private BoundedCharSequence(String value) {
            this.value = value;
            this.remaining = Math.max(100_000L, Math.min(MAX_REGEX_CHAR_ACCESSES, value.length() * 1_000L));
        }

        @Override
        public int length() {
            return value.length();
        }

        @Override
        public char charAt(int index) {
            if (remaining-- <= 0) {
                throw new RegexLimitExceeded();
            }
            return value.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return value.subSequence(start, end);
        }

        @Override
        public String toString() {
            return value;
        }
    }

    private static final class RegexLimitExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private enum ValueType { NULL, BOOLEAN, NUMBER, STRING, ARRAY, OBJECT }

    private record JsonValue(ValueType type, Object data) {
        private static final JsonValue NULL = new JsonValue(ValueType.NULL, null);

        @SuppressWarnings("unchecked")
        List<JsonValue> arrayValues() {
            return (List<JsonValue>) data;
        }

        @SuppressWarnings("unchecked")
        Map<String, JsonValue> objectValues() {
            return (Map<String, JsonValue>) data;
        }
    }

    private static final class Schema {
        private Set<String> types = Set.of();
        private List<String> required = List.of();
        private Map<String, Schema> properties = Map.of();
        private boolean additionalAllowed = true;
        private Schema additionalSchema;
        private Schema items;
        private List<JsonValue> enumValues;
        private boolean hasConst;
        private JsonValue constant;
        private String format;
        private Pattern pattern;
        private BigDecimal minLength;
        private BigDecimal maxLength;
        private BigDecimal minimum;
        private BigDecimal maximum;
        private BigDecimal exclusiveMinimum;
        private BigDecimal exclusiveMaximum;
        private BigDecimal minItems;
        private BigDecimal maxItems;
        private BigDecimal minProperties;
        private BigDecimal maxProperties;
        private Boolean uniqueItems;
    }

    private static final class Budget {
        private final int maximumNodes;
        private int nodes;
        private long textCodePoints;

        private Budget(int maximumNodes) {
            this.maximumNodes = maximumNodes;
        }

        private void node(String path) {
            if (++nodes > maximumNodes) {
                throw invalid(path, "exceeds the validation node limit");
            }
        }

        private void text(String value, String path) {
            int length = value.codePointCount(0, value.length());
            if (length > MAX_STRING_CODE_POINTS || length > MAX_TEXT_CODE_POINTS - textCodePoints) {
                throw invalid(path, "exceeds the validation text limit");
            }
            textCodePoints += length;
        }

        private void key(String value, String path) {
            text(value, path);
            if (value.codePointCount(0, value.length()) > MAX_KEY_CODE_POINTS) {
                throw invalid(path, "has a key that exceeds the validation limit");
            }
        }
    }

    private static final class ValueNormalizer {
        private final Budget budget;
        private final IdentityHashMap<Object, Boolean> active = new IdentityHashMap<>();

        private ValueNormalizer(Budget budget) {
            this.budget = budget;
        }

        private JsonValue read(Object raw, String path, int depth) {
            if (depth > MAX_DEPTH) {
                throw invalid(path, "exceeds the maximum nesting depth");
            }
            budget.node(path);
            if (raw == null) {
                return JsonValue.NULL;
            }
            if (raw instanceof String text) {
                budget.text(text, path);
                return new JsonValue(ValueType.STRING, text);
            }
            if (raw instanceof Boolean bool) {
                return new JsonValue(ValueType.BOOLEAN, bool);
            }
            if (raw instanceof Number number) {
                return new JsonValue(ValueType.NUMBER, decimal(number, path, budget));
            }
            if (raw instanceof Map<?, ?> map) {
                return readMap(map, path, depth);
            }
            if (raw instanceof List<?> list) {
                return readList(list, path, depth);
            }
            if (raw.getClass().isArray()) {
                return readArray(raw, path, depth);
            }
            throw invalid(path, "contains a value that is not JSON-compatible");
        }

        private JsonValue readMap(Map<?, ?> map, String path, int depth) {
            if (map.size() > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "exceeds the maximum object size");
            }
            enter(map, path);
            try {
                List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
                for (Map.Entry<?, ?> entry : entries) {
                    if (!(entry.getKey() instanceof String)) {
                        throw invalid(path, "contains a non-string object key");
                    }
                }
                entries.sort(Comparator.comparing(entry -> (String) entry.getKey()));
                for (Map.Entry<?, ?> entry : entries) {
                    budget.key((String) entry.getKey(), path);
                }
                Map<String, JsonValue> values = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : entries) {
                    String key = (String) entry.getKey();
                    values.put(key, read(entry.getValue(), propertyPath(path, key), depth + 1));
                }
                return new JsonValue(ValueType.OBJECT, Collections.unmodifiableMap(values));
            } finally {
                active.remove(map);
            }
        }

        private JsonValue readList(List<?> list, String path, int depth) {
            if (list.size() > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "exceeds the maximum array size");
            }
            enter(list, path);
            try {
                List<Object> copy = new ArrayList<>(list);
                List<JsonValue> values = new ArrayList<>(copy.size());
                for (int index = 0; index < copy.size(); index++) {
                    values.add(read(copy.get(index), path + "[" + index + "]", depth + 1));
                }
                return new JsonValue(ValueType.ARRAY, List.copyOf(values));
            } finally {
                active.remove(list);
            }
        }

        private JsonValue readArray(Object array, String path, int depth) {
            int length = java.lang.reflect.Array.getLength(array);
            if (length > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "exceeds the maximum array size");
            }
            enter(array, path);
            try {
                List<JsonValue> values = new ArrayList<>(length);
                for (int index = 0; index < length; index++) {
                    values.add(read(java.lang.reflect.Array.get(array, index), path + "[" + index + "]", depth + 1));
                }
                return new JsonValue(ValueType.ARRAY, List.copyOf(values));
            } finally {
                active.remove(array);
            }
        }

        private void enter(Object value, String path) {
            if (active.containsKey(value)) {
                throw invalid(path, "contains a cyclic value");
            }
            active.put(value, Boolean.TRUE);
        }
    }

    private static final class SchemaCompiler {
        private final Budget budget = new Budget(MAX_SCHEMA_NODES);
        private final ValueNormalizer literals = new ValueNormalizer(new Budget(MAX_VALUE_NODES));
        private final IdentityHashMap<Object, Boolean> active = new IdentityHashMap<>();

        private Schema compile(Map<String, Object> root) {
            return compile(root, "$", 0);
        }

        private Schema compile(Object raw, String path, int depth) {
            if (depth > MAX_DEPTH) {
                throw invalid(path, "schema exceeds the maximum nesting depth");
            }
            if (!(raw instanceof Map<?, ?> map)) {
                throw invalid(path, "has an invalid schema object");
            }
            if (map.size() > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "schema exceeds the maximum object size");
            }
            budget.node(path);
            if (active.containsKey(map)) {
                throw invalid(path, "schema contains a cycle");
            }
            active.put(map, Boolean.TRUE);
            try {
                List<String> names = schemaNames(map, path);
                for (String name : names) {
                    if (!SCHEMA_FIELDS.contains(name)) {
                        throw invalid(path, "contains an unsupported schema field");
                    }
                }
                Schema schema = new Schema();
                compileType(schema, map, path);
                for (String name : STRING_ANNOTATIONS) {
                    if (map.containsKey(name)) {
                        String text = stringKeyword(map, name, path, budget);
                        if ("format".equals(name)) {
                            schema.format = text;
                        }
                    }
                }
                compileRequired(schema, map, path);
                compileProperties(schema, map, path, depth);
                compileAdditionalProperties(schema, map, path, depth);
                if (map.containsKey("items")) {
                    schema.items = compile(map.get("items"), path + "[]", depth + 1);
                }
                compileLiterals(schema, map, path);
                compileBounds(schema, map, path);
                if (map.containsKey("uniqueItems")) {
                    if (!(map.get("uniqueItems") instanceof Boolean uniqueItems)) {
                        throw invalid(path, "contains invalid uniqueItems");
                    }
                    schema.uniqueItems = uniqueItems;
                }
                if (map.containsKey("pattern")) {
                    String pattern = stringKeyword(map, "pattern", path, budget);
                    if (pattern.codePointCount(0, pattern.length()) > MAX_PATTERN_CODE_POINTS) {
                        throw invalid(path, "pattern exceeds the validation limit");
                    }
                    try {
                        schema.pattern = Pattern.compile(pattern);
                    } catch (PatternSyntaxException | StackOverflowError error) {
                        throw invalid(path, "contains an invalid pattern");
                    }
                }
                return schema;
            } finally {
                active.remove(map);
            }
        }

        private List<String> schemaNames(Map<?, ?> map, String path) {
            List<String> names = new ArrayList<>(map.size());
            for (Object key : map.keySet()) {
                if (!(key instanceof String name)) {
                    throw invalid(path, "contains a non-string schema key");
                }
                names.add(name);
            }
            names.sort(Comparator.naturalOrder());
            for (String name : names) {
                budget.key(name, path);
            }
            return names;
        }

        private void compileType(Schema schema, Map<?, ?> map, String path) {
            if (!map.containsKey("type")) {
                return;
            }
            Object raw = map.get("type");
            List<?> values = raw instanceof List<?> list ? list : Collections.singletonList(raw);
            if (values.isEmpty() || values.size() > SCHEMA_TYPES.size()) {
                throw invalid(path, "contains an invalid type");
            }
            Set<String> types = new HashSet<>();
            for (Object value : values) {
                if (!(value instanceof String type) || !SCHEMA_TYPES.contains(type) || !types.add(type)) {
                    throw invalid(path, "contains an invalid or duplicate type");
                }
            }
            schema.types = Set.copyOf(types);
        }

        private void compileRequired(Schema schema, Map<?, ?> map, String path) {
            if (!map.containsKey("required")) {
                return;
            }
            Object raw = map.get("required");
            if (!(raw instanceof List<?> list) || list.size() > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "contains an invalid required list");
            }
            Set<String> seen = new HashSet<>();
            List<String> required = new ArrayList<>(list.size());
            for (Object value : list) {
                if (!(value instanceof String key) || key.isBlank() || !seen.add(key)) {
                    throw invalid(path, "contains an invalid or duplicate required property");
                }
                budget.key(key, path);
                required.add(key);
            }
            schema.required = List.copyOf(required);
        }

        private void compileProperties(Schema schema, Map<?, ?> map, String path, int depth) {
            if (!map.containsKey("properties")) {
                return;
            }
            Object raw = map.get("properties");
            if (!(raw instanceof Map<?, ?> properties) || properties.size() > MAX_CONTAINER_ENTRIES) {
                throw invalid(path, "contains invalid properties");
            }
            List<String> names = schemaNames(properties, path);
            Map<String, Schema> compiled = new LinkedHashMap<>();
            for (String name : names) {
                compiled.put(name, compile(properties.get(name), propertyPath(path, name), depth + 1));
            }
            schema.properties = Collections.unmodifiableMap(compiled);
        }

        private void compileAdditionalProperties(Schema schema, Map<?, ?> map, String path, int depth) {
            if (!map.containsKey("additionalProperties")) {
                return;
            }
            Object raw = map.get("additionalProperties");
            if (raw instanceof Boolean allowed) {
                schema.additionalAllowed = allowed;
            } else if (raw instanceof Map<?, ?> additionalSchema) {
                schema.additionalSchema = compile(additionalSchema, path + ".*", depth + 1);
            } else {
                throw invalid(path, "contains invalid additionalProperties");
            }
        }

        private void compileLiterals(Schema schema, Map<?, ?> map, String path) {
            if (map.containsKey("enum")) {
                Object raw = map.get("enum");
                if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > MAX_CONTAINER_ENTRIES) {
                    throw invalid(path, "contains an invalid enum");
                }
                List<JsonValue> values = new ArrayList<>(list.size());
                for (int index = 0; index < list.size(); index++) {
                    values.add(literals.read(list.get(index), path + "[" + index + "]", 0));
                }
                schema.enumValues = List.copyOf(values);
            }
            if (map.containsKey("const")) {
                schema.hasConst = true;
                schema.constant = literals.read(map.get("const"), path, 0);
            }
            if (map.containsKey("default")) {
                literals.read(map.get("default"), path, 0);
            }
            if (map.containsKey("examples")) {
                Object raw = map.get("examples");
                if (!(raw instanceof List<?> list) || list.size() > MAX_CONTAINER_ENTRIES) {
                    throw invalid(path, "contains invalid examples");
                }
                for (int index = 0; index < list.size(); index++) {
                    literals.read(list.get(index), path + "[" + index + "]", 0);
                }
            }
        }

        private void compileBounds(Schema schema, Map<?, ?> map, String path) {
            for (String name : NON_NEGATIVE_INTEGER_FIELDS) {
                if (!map.containsKey(name)) {
                    continue;
                }
                BigDecimal value = decimal(map.get(name), path, budget);
                if (value.signum() < 0 || value.scale() > 0) {
                    throw invalid(path, "contains an invalid " + name);
                }
                switch (name) {
                    case "minLength" -> schema.minLength = value;
                    case "maxLength" -> schema.maxLength = value;
                    case "minItems" -> schema.minItems = value;
                    case "maxItems" -> schema.maxItems = value;
                    case "minProperties" -> schema.minProperties = value;
                    case "maxProperties" -> schema.maxProperties = value;
                    default -> { }
                }
            }
            for (String name : NUMERIC_FIELDS) {
                if (!map.containsKey(name)) {
                    continue;
                }
                BigDecimal value = decimal(map.get(name), path, budget);
                switch (name) {
                    case "minimum" -> schema.minimum = value;
                    case "maximum" -> schema.maximum = value;
                    case "exclusiveMinimum" -> schema.exclusiveMinimum = value;
                    case "exclusiveMaximum" -> schema.exclusiveMaximum = value;
                    default -> { }
                }
            }
            checkInverted(schema.minLength, schema.maxLength, path);
            checkInverted(schema.minItems, schema.maxItems, path);
            checkInverted(schema.minProperties, schema.maxProperties, path);
            checkInverted(schema.minimum, schema.maximum, path);
            checkInverted(schema.exclusiveMinimum, schema.exclusiveMaximum, path);
        }

        private void checkInverted(BigDecimal minimum, BigDecimal maximum, String path) {
            if (minimum != null && maximum != null && minimum.compareTo(maximum) > 0) {
                throw invalid(path, "contains an inverted schema range");
            }
        }

        private String stringKeyword(Map<?, ?> map, String name, String path, Budget textBudget) {
            Object value = map.get(name);
            if (!(value instanceof String text)) {
                throw invalid(path, "contains an invalid " + name);
            }
            textBudget.text(text, path);
            return text;
        }
    }

    private static BigDecimal decimal(Object raw, String path, Budget budget) {
        if (!(raw instanceof Number number)) {
            throw invalid(path, "contains a non-numeric schema constraint");
        }
        if (number instanceof BigDecimal value) {
            if (value.precision() > MAX_NUMBER_DIGITS) {
                throw invalid(path, "contains a number that exceeds the validation limit");
            }
            return normalizeDecimal(value);
        }
        if (number instanceof BigInteger value) {
            if (value.bitLength() > MAX_NUMBER_DIGITS * 4) {
                throw invalid(path, "contains a number that exceeds the validation limit");
            }
            return normalizeDecimal(new BigDecimal(value));
        }
        if (number instanceof Double || number instanceof Float) {
            double value = number.doubleValue();
            if (!Double.isFinite(value)) {
                throw invalid(path, "contains a non-finite number");
            }
            return normalizeDecimal(new BigDecimal(number.toString()));
        }
        if (number instanceof Byte || number instanceof Short || number instanceof Integer || number instanceof Long) {
            return normalizeDecimal(BigDecimal.valueOf(number.longValue()));
        }
        String text = number.toString();
        budget.text(text, path);
        if (text.length() > MAX_NUMBER_DIGITS) {
            throw invalid(path, "contains a number that exceeds the validation limit");
        }
        try {
            return normalizeDecimal(new BigDecimal(text));
        } catch (NumberFormatException error) {
            throw invalid(path, "contains an invalid number");
        }
    }

    private static BigDecimal normalizeDecimal(BigDecimal value) {
        return value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
    }
}
