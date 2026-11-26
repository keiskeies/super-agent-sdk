package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonSchemaValidatorTest {
    @Test
    void acceptsNestedObjectsAndDoesNotApplyDefaults() {
        Map<String, Object> schema = schema(
                "type", "object",
                "required", List.of("user", "tags"),
                "additionalProperties", false,
                "properties", schema(
                        "user", schema(
                                "type", "object",
                                "required", List.of("name"),
                                "additionalProperties", false,
                                "properties", schema(
                                        "name", schema("type", "string", "minLength", 1),
                                        "age", schema("type", "integer", "minimum", 0))),
                        "tags", schema("type", "array", "minItems", 1, "uniqueItems", true,
                                "items", schema("type", "string")),
                        "enabled", schema("type", "boolean", "default", true)));

        Map<String, Object> arguments = arguments(
                "user", arguments("name", "Ada", "age", new BigDecimal("37.0")),
                "tags", List.of("one", "two"));

        JsonSchemaValidator.validate(schema, arguments);

        assertFalse(arguments.containsKey("enabled"));
        assertFalse(((Map<?, ?>) arguments.get("user")).containsKey("default"));
    }

    @Test
    void supportsPrimitiveTypesAndUnionArrays() {
        JsonSchemaValidator.validateValue(schema("type", "string"), "text");
        JsonSchemaValidator.validateValue(schema("type", "integer"), new BigDecimal("2.000"));
        JsonSchemaValidator.validateValue(schema("type", "integer"), BigInteger.TEN);
        JsonSchemaValidator.validateValue(schema("type", "number"), new BigDecimal("2.5"));
        JsonSchemaValidator.validateValue(schema("type", "boolean"), false);
        JsonSchemaValidator.validateValue(schema("type", "null"), null);

        Map<String, Object> union = schema("type", List.of("string", "null"));
        JsonSchemaValidator.validateValue(union, "text");
        JsonSchemaValidator.validateValue(union, null);
        rejects(union, 1, "$");

        rejects(schema("type", "integer"), new BigDecimal("2.5"), "$");
        rejects(schema("type", "number"), "2", "$");
        rejects(schema("type", "boolean"), 1, "$");
    }

    @Test
    void validatesNestedPropertiesAndArrayItemsWithPrecisePaths() {
        Map<String, Object> schema = schema("type", "object", "properties", schema(
                "config", schema("type", "object", "properties", schema(
                        "ports", schema("type", "array", "items", schema("type", "integer"))))));

        SuperAgentException error = rejects(schema, arguments(
                "config", arguments("ports", List.of(80, "private-value"))), "$.config.ports[1]");

        assertFalse(error.getMessage().contains("private-value"));
    }

    @Test
    void requiredDistinguishesMissingPropertiesFromExplicitNull() {
        Map<String, Object> required = schema("type", "object", "required", List.of("token"));
        rejects(required, arguments(), "$.token");

        Map<String, Object> nullable = schema("type", "object", "required", List.of("token"),
                "properties", schema("token", schema("type", List.of("string", "null"))));
        JsonSchemaValidator.validate(nullable, arguments("token", null));
        rejects(nullable, arguments("token", 7), "$.token");
    }

    @Test
    void supportsAdditionalPropertiesFalseAndSchema() {
        Map<String, Object> closed = schema("type", "object", "additionalProperties", false,
                "properties", schema("known", schema("type", "string")));
        JsonSchemaValidator.validate(closed, arguments("known", "yes"));
        rejects(closed, arguments("extra", "secret"), "$.extra");

        Map<String, Object> typedExtras = schema("type", "object", "additionalProperties", schema("type", "integer"));
        JsonSchemaValidator.validate(typedExtras, arguments("first", 1, "second", 2));
        rejects(typedExtras, arguments("extra", "secret"), "$.extra");

        Map<String, Object> open = schema("type", "object");
        JsonSchemaValidator.validate(open, arguments("anything", java.util.Arrays.asList(1, true, null)));
    }

    @Test
    void enumAndConstUseDeepStructuralEquality() {
        Map<String, Object> expected = arguments("a", List.of(1, new BigDecimal("2.0")), "b", true);
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("b", true);
        reordered.put("a", List.of(new BigDecimal("1.00"), 2));

        Map<String, Object> enumSchema = schema("enum", List.of(expected));
        JsonSchemaValidator.validateValue(enumSchema, reordered);
        rejects(enumSchema, arguments("a", List.of(2, 1), "b", true), "$");

        Map<String, Object> constSchema = schema("const", expected);
        JsonSchemaValidator.validateValue(constSchema, reordered);
        rejects(constSchema, arguments("a", List.of(1, 2), "b", false), "$");

        JsonSchemaValidator.validateValue(schema("const", null), null);
        rejects(schema("const", null), "null", "$");
        JsonSchemaValidator.validateValue(schema("enum", java.util.Arrays.asList("x", null)), null);
    }

    @Test
    void measuresStringLengthInUnicodeCodePointsAndUsesJavaRegexSearch() {
        Map<String, Object> oneCodePoint = schema("type", "string", "minLength", 1, "maxLength", 1);
        JsonSchemaValidator.validateValue(oneCodePoint, "😀");
        rejects(oneCodePoint, "😀x", "$");

        JsonSchemaValidator.validateValue(schema("type", "string", "pattern", "BC"), "ABCD");
        JsonSchemaValidator.validateValue(schema("type", "string", "pattern", "^[0-9]+$"), "123");
        rejects(schema("type", "string", "pattern", "^[0-9]+$"), "abc", "$");
    }

    @Test
    void boundsCatastrophicJavaRegexMatching() {
        SuperAgentException error = rejects(schema("type", "string", "pattern", "(a+)+$"),
                "a".repeat(20_000) + "!", "$");
        assertTrue(error.getMessage().contains("pattern matching exceeds the validation limit"));
    }

    @Test
    void comparesNumbersWithBigDecimalPrecision() {
        Map<String, Object> largeBounds = schema("type", "number",
                "minimum", new BigDecimal("9007199254740993"),
                "maximum", new BigDecimal("9007199254740995"));
        Map<String, Object> fractionalBounds = schema("type", "number",
                "exclusiveMinimum", new BigDecimal("0.1000000000000000000000"),
                "exclusiveMaximum", new BigDecimal("0.1000000000000000000002"));

        rejects(largeBounds, new BigDecimal("9007199254740992"), "$");
        JsonSchemaValidator.validateValue(largeBounds, new BigDecimal("9007199254740993"));
        rejects(fractionalBounds, new BigDecimal("0.1000000000000000000000"), "$");
        rejects(fractionalBounds, new BigDecimal("0.1000000000000000000002"), "$");
        JsonSchemaValidator.validateValue(fractionalBounds, new BigDecimal("0.1000000000000000000001"));
    }

    @Test
    void rejectsNonFiniteNumbers() {
        rejects(schema("type", "number"), Double.NaN, "$");
        rejects(schema("type", "number"), Double.POSITIVE_INFINITY, "$");
        rejects(schema("type", "number"), Float.NEGATIVE_INFINITY, "$");
        rejects(schema("minimum", Double.NaN), 0, "$");
    }

    @Test
    void enforcesArrayBoundsAndCanonicalUniqueness() {
        Map<String, Object> bounded = schema("type", "array", "minItems", 2, "maxItems", 3);
        JsonSchemaValidator.validateValue(bounded, List.of(1, 2));
        rejects(bounded, List.of(1), "$");
        rejects(bounded, List.of(1, 2, 3, 4), "$");

        Map<String, Object> unique = schema("type", "array", "uniqueItems", true);
        JsonSchemaValidator.validateValue(unique, List.of("a", "b"));
        JsonSchemaValidator.validateValue(schema("type", "array", "uniqueItems", false), List.of(1, 1));
        rejects(unique, List.of(1, new BigDecimal("1.0")), "$[1]");
        rejects(unique, List.of(
                arguments("a", 1, "b", 2),
                arguments("b", new BigDecimal("2.0"), "a", new BigDecimal("1.00"))), "$[1]");
        JsonSchemaValidator.validateValue(unique, List.of(
                arguments("a", 1, "b", 2), arguments("a", 1, "b", 3)));
    }

    @Test
    void enforcesObjectPropertyBounds() {
        Map<String, Object> bounded = schema("type", "object", "minProperties", 1, "maxProperties", 2);
        JsonSchemaValidator.validateValue(bounded, arguments("a", 1));
        JsonSchemaValidator.validateValue(bounded, arguments("a", 1, "b", 2));
        rejects(bounded, arguments(), "$");
        rejects(bounded, arguments("a", 1, "b", 2, "c", 3), "$");
    }

    @Test
    void validatesKnownFormatsAndIgnoresUnknownFormats() {
        Map<String, Object> email = schema("type", "string", "format", "email");
        JsonSchemaValidator.validateValue(email, "user.name+tag@example.com");
        rejects(email, "not-an-email", "$");
        rejects(email, "user..name@example.com", "$");

        Map<String, Object> uri = schema("type", "string", "format", "uri");
        JsonSchemaValidator.validateValue(uri, "https://example.com/a?b=c#d");
        JsonSchemaValidator.validateValue(uri, "urn:isbn:0451450523");
        rejects(uri, "/relative/path", "$");
        rejects(uri, "https://example.com/a b", "$");

        Map<String, Object> uuid = schema("type", "string", "format", "uuid");
        JsonSchemaValidator.validateValue(uuid, "123e4567-e89b-12d3-a456-426614174000");
        rejects(uuid, "not-a-uuid", "$");

        Map<String, Object> date = schema("type", "string", "format", "date");
        JsonSchemaValidator.validateValue(date, "2024-02-29");
        rejects(date, "2023-02-29", "$");
        rejects(date, "2024-2-29", "$");

        Map<String, Object> dateTime = schema("type", "string", "format", "date-time");
        JsonSchemaValidator.validateValue(dateTime, "2024-02-29T23:59:59Z");
        JsonSchemaValidator.validateValue(dateTime, "2024-02-29t23:59:59.123456z");
        JsonSchemaValidator.validateValue(dateTime, "2024-02-29T23:59:59+05:30");
        rejects(dateTime, "2024-02-29T23:59:59", "$");
        rejects(dateTime, "2024-02-29T24:00:00Z", "$");
        rejects(dateTime, "2024-02-29T23:59:59+24:00", "$");

        JsonSchemaValidator.validateValue(schema("type", "string", "format", "custom-future-format"), "anything at all!");
    }

    @Test
    void messagesIncludeEscapedPathsButNeverArgumentOrEnumValues() {
        Map<String, Object> schema = schema("type", "object", "properties", schema(
                "api-key", schema("type", "string", "minLength", 20, "enum", List.of("allowed-secret"))));
        SuperAgentException error = rejects(schema, arguments("api-key", "actual-secret"), "$[\"api-key\"]");

        assertFalse(error.getMessage().contains("actual-secret"));
        assertFalse(error.getMessage().contains("allowed-secret"));
        assertEquals(ErrorCode.TOOL_ARGUMENT_INVALID, error.getCode());
        assertFalse(error.isRetryable());
        assertTrue(error.getDetails().isEmpty());

        Map<String, Object> newlineSchema = schema("type", "object", "properties", schema(
                "line\nbreak", schema("type", "integer")));
        SuperAgentException newlineError = rejects(newlineSchema, arguments("line\nbreak", "hidden-value"), "$[\"line\\nbreak\"]");
        assertFalse(newlineError.getMessage().contains("\n"));
        assertFalse(newlineError.getMessage().contains("hidden-value"));
    }

    @Test
    void validationErrorsAreDeterministicAcrossMapIterationOrder() {
        Map<String, Object> schema = schema("type", "object", "properties", schema(
                "a", schema("type", "integer"), "b", schema("type", "integer")));
        Map<String, Object> first = new HashMap<>();
        first.put("b", "second-secret");
        first.put("a", "first-secret");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("a", "first-secret");
        second.put("b", "second-secret");

        SuperAgentException firstError = rejects(schema, first, "$.a");
        SuperAgentException secondError = rejects(schema, second, "$.a");
        assertEquals(firstError.getMessage(), secondError.getMessage());
        assertFalse(firstError.getMessage().contains("secret"));
    }

    @Test
    void acceptsSchemaAnnotationsWithoutMutatingInput() {
        Map<String, Object> schema = schema(
                "$schema", "https://json-schema.org/draft/2020-12/schema",
                "$id", "https://example.com/tool.schema.json",
                "title", "Example",
                "description", "A documented schema",
                "type", "object",
                "default", arguments("unused", true),
                "examples", List.of(arguments("name", "Ada")),
                "properties", schema("name", schema("type", "string")));
        Map<String, Object> input = arguments("name", "Ada");
        JsonSchemaValidator.validate(schema, input);
        assertEquals(arguments("name", "Ada"), input);
    }

    @Test
    void rejectsMalformedSchemasSafely() {
        List<Map<String, Object>> malformed = new ArrayList<>();
        malformed.add(schema("unknownKeyword", true));
        malformed.add(schema("type", "date"));
        malformed.add(schema("type", null));
        malformed.add(schema("type", List.of("string", "string")));
        malformed.add(schema("type", List.of()));
        malformed.add(schema("enum", List.of()));
        malformed.add(schema("required", List.of("a", "a")));
        malformed.add(schema("required", "a"));
        malformed.add(schema("properties", List.of()));
        malformed.add(schema("additionalProperties", "false"));
        malformed.add(schema("items", false));
        malformed.add(schema("minimum", "secret-bound"));
        malformed.add(schema("minLength", -1));
        malformed.add(schema("maxItems", new BigDecimal("1.5")));
        malformed.add(schema("minLength", 5, "maxLength", 2));
        malformed.add(schema("minimum", 2, "maximum", 1));
        malformed.add(schema("pattern", "["));
        malformed.add(schema("format", 1));

        for (Map<String, Object> schema : malformed) {
            SuperAgentException error = rejects(schema, arguments(), "$");
            assertFalse(error.getMessage().contains("secret-bound"));
        }
        rejects(null, arguments(), "$");
    }

    @Test
    void rejectsCyclicArgumentsAndSchemas() {
        Map<String, Object> cyclicObject = new LinkedHashMap<>();
        cyclicObject.put("self", cyclicObject);
        rejects(schema(), cyclicObject, "$.self");

        List<Object> cyclicArray = new ArrayList<>();
        cyclicArray.add(cyclicArray);
        rejects(schema(), cyclicArray, "$[0]");

        Map<String, Object> cyclicSchema = new LinkedHashMap<>();
        cyclicSchema.put("items", cyclicSchema);
        rejects(cyclicSchema, List.of(), "$[]");
    }

    @Test
    void rejectsNonJsonValuesAndNonStringObjectKeys() {
        rejects(schema(), Set.of(1, 2), "$");
        rejects(schema(), new Object(), "$");
        Map<Object, Object> nonStringKeys = new LinkedHashMap<>();
        nonStringKeys.put(1, "secret");
        rejects(schema(), nonStringKeys, "$");
    }

    @Test
    void enforcesDepthAndContainerLimits() {
        Object deep = null;
        for (int index = 0; index < 66; index++) {
            List<Object> parent = new ArrayList<>();
            parent.add(deep);
            deep = parent;
        }
        rejects(schema(), deep, "$");

        rejects(schema(), Collections.nCopies(10_001, 1), "$");
    }

    @Test
    void enforcesTextKeyAndNodeLimits() {
        rejects(schema(), "x".repeat(100_001), "$");
        rejects(schema(), arguments("k".repeat(1_025), "secret"), "$");

        List<Object> wideAndNested = new ArrayList<>(10_000);
        for (int index = 0; index < 10_000; index++) {
            wideAndNested.add(Collections.nCopies(11, 0));
        }
        rejects(schema(), wideAndNested, "$");
    }

    @Test
    void supportsJavaArraysAsJsonArrays() {
        JsonSchemaValidator.validateValue(schema("type", "array", "items", schema("type", "integer")), new int[] {1, 2});
        rejects(schema("type", "array", "items", schema("type", "integer")), new Object[] {1, "secret"}, "$[1]");
    }

    private static Map<String, Object> schema(Object... entries) {
        return map(entries);
    }

    private static Map<String, Object> arguments(Object... entries) {
        return map(entries);
    }

    private static Map<String, Object> map(Object... entries) {
        if (entries.length % 2 != 0) {
            throw new IllegalArgumentException("Expected key/value pairs");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            result.put((String) entries[index], entries[index + 1]);
        }
        return result;
    }

    private static SuperAgentException rejects(Map<String, Object> schema, Object value, String expectedPath) {
        SuperAgentException error = assertThrows(SuperAgentException.class,
                () -> JsonSchemaValidator.validateValue(schema, value));
        assertEquals(ErrorCode.TOOL_ARGUMENT_INVALID, error.getCode());
        assertTrue(error.getMessage().contains(" at " + expectedPath), error.getMessage());
        return error;
    }
}
