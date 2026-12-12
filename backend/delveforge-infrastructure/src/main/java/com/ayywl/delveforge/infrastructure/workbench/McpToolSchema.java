package com.ayywl.delveforge.infrastructure.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将外部 schema 限定到模型适配器通用的子集。执行时以同一冻结定义校验实际参数。 */
final class McpToolSchema {
    private static final Set<String> TYPES = Set.of("object", "array", "string", "integer", "number", "boolean");
    // x-mcp-header 是远端的提示。这里仍以 JSON arguments 传输参数，HTTP 头只来自宿主配置。
    private static final Set<String> ANNOTATIONS = Set.of("title", "default", "examples", "$schema", "$comment",
            "x-mcp-header");
    private static final Set<String> COMMON = Set.of("type", "description", "enum");
    private static final Map<String, Set<String>> KEYWORDS = Map.of(
            "object", Set.of("properties", "required", "additionalProperties"),
            "array", Set.of("items", "minItems", "maxItems"),
            "string", Set.of("minLength", "maxLength", "format"),
            "integer", Set.of("minimum", "maximum", "exclusiveMinimum"),
            "number", Set.of("minimum", "maximum", "exclusiveMinimum"),
            "boolean", Set.of());
    private static final String DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema";
    private static final Set<String> NUMERIC_BOUNDS = Set.of("minimum", "maximum", "exclusiveMinimum");
    private static final int MAX_BYTES = 8 * 1024;

    private McpToolSchema() {}

    static ObjectNode adapt(ObjectMapper json, JsonNode raw, Map<String, List<JsonNode>> constraints) {
        checkSize(raw);
        require("object".equals(raw.path("type").asText()));
        // MCP 未指定方言时使用 2020-12，其标准方言将 format 作为注解。
        if (raw.has("$schema")) {
            String dialect = raw.get("$schema").textValue();
            require(DRAFT_2020_12.equals(dialect) || (DRAFT_2020_12 + "#").equals(dialect));
        }
        ObjectNode schema = portable(json, raw, 0);
        for (var entry : constraints.entrySet()) {
            JsonNode property = schema.path("properties").path(entry.getKey());
            var intersection = entry.getValue().stream().distinct().filter(value -> valid(property, value)).toList();
            require(property instanceof ObjectNode && !intersection.isEmpty());
            ((ObjectNode) property).set("enum", json.valueToTree(intersection));
            var required = schema.withArray("required");
            if (required.valueStream().noneMatch(value -> entry.getKey().equals(value.asText()))) {
                required.add(entry.getKey());
            }
        }
        checkSize(schema);
        return schema;
    }

    static void checkSize(JsonNode schema) {
        require(schema != null && schema.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES);
    }

    private static ObjectNode portable(ObjectMapper json, JsonNode raw, int depth) {
        require(depth == 0 || !raw.has("$schema"));
        String type = raw.path("type").asText("");
        require(depth <= 6 && raw.isObject() && TYPES.contains(type));
        ObjectNode schema = json.createObjectNode().put("type", type);
        for (var field : raw.properties()) {
            String key = field.getKey();
            require(COMMON.contains(key) || ANNOTATIONS.contains(key) || KEYWORDS.get(type).contains(key));
            if (key.equals("description")) {
                require(field.getValue().isTextual());
                schema.put(key, boundedText(field.getValue().asText(), 400));
            } else if (Set.of("minLength", "maxLength", "minItems", "maxItems").contains(key)) {
                require(field.getValue().isIntegralNumber() && field.getValue().canConvertToInt()
                        && field.getValue().intValue() >= 0);
                schema.set(key, field.getValue());
            } else if (key.equals("format")) {
                require(field.getValue().isTextual());
                schema.set(key, field.getValue());
            } else if (NUMERIC_BOUNDS.contains(key)) {
                require(exactNumber(field.getValue()));
                schema.set(key, field.getValue());
            }
        }
        if (type.equals("object")) {
            JsonNode declared = raw.path("properties");
            require(declared.isMissingNode() || declared.isObject() && declared.size() <= 32);
            require(!raw.has("additionalProperties") || raw.get("additionalProperties").isBoolean());
            var properties = schema.putObject("properties");
            for (var field : declared.properties()) {
                require(field.getKey().matches("[A-Za-z0-9_.-]{1,80}"));
                properties.set(field.getKey(), portable(json, field.getValue(), depth + 1));
            }
            var names = new HashSet<String>();
            JsonNode required = raw.path("required");
            require(required.isMissingNode() || required.isArray());
            for (JsonNode name : required) {
                require(name.isTextual() && properties.has(name.asText()) && names.add(name.asText()));
            }
            if (!names.isEmpty()) {
                schema.set("required", required);
            }
            schema.put("additionalProperties", false);
        } else if (type.equals("array")) {
            schema.set("items", portable(json, raw.path("items"), depth + 1));
        }
        if (raw.has("enum")) {
            JsonNode values = raw.get("enum");
            require(values.isArray() && !values.isEmpty() && values.size() <= 64
                    && values.valueStream().allMatch(value -> value.isValueNode() && valid(schema, value)));
            schema.set("enum", values);
        }
        return schema;
    }

    static boolean valid(JsonNode schema, JsonNode value) {
        if (value == null || schema.has("enum")
                && schema.get("enum").valueStream().noneMatch(allowed -> sameValue(allowed, value))) {
            return false;
        }
        return switch (schema.path("type").asText("")) {
            case "object" -> value.isObject() && schema.path("required").valueStream()
                    .allMatch(name -> value.has(name.asText())) && value.properties().stream().allMatch(
                            field -> valid(schema.path("properties").path(field.getKey()), field.getValue()));
            case "array" -> value.isArray() && within(value.size(), schema.path("minItems"), schema.path("maxItems"))
                    && value.valueStream().allMatch(item -> valid(schema.path("items"), item));
            case "string" -> value.isTextual() && within(value.textValue().codePointCount(0, value.textValue().length()),
                    schema.path("minLength"), schema.path("maxLength"));
            case "integer" -> value.isIntegralNumber() && numericRange(value, schema);
            case "number" -> exactNumber(value) && numericRange(value, schema);
            case "boolean" -> value.isBoolean();
            default -> false;
        };
    }

    private static boolean sameValue(JsonNode first, JsonNode second) {
        return exactNumber(first) && exactNumber(second)
                ? first.decimalValue().compareTo(second.decimalValue()) == 0 : first.equals(second);
    }

    private static boolean exactNumber(JsonNode value) {
        // 不接受已经转成二进制浮点的数值。工具传输和提议读取均直接解析十进制。
        return value.isIntegralNumber() || value.isBigDecimal();
    }

    private static boolean numericRange(JsonNode value, JsonNode schema) {
        for (String key : NUMERIC_BOUNDS) {
            if (schema.has(key) && !exactNumber(schema.get(key))) {
                return false;
            }
        }
        var decimal = value.decimalValue();
        return (!schema.has("minimum") || decimal.compareTo(schema.get("minimum").decimalValue()) >= 0)
                && (!schema.has("exclusiveMinimum") || decimal.compareTo(schema.get("exclusiveMinimum").decimalValue()) > 0)
                && (!schema.has("maximum") || decimal.compareTo(schema.get("maximum").decimalValue()) <= 0);
    }

    private static boolean within(int value, JsonNode min, JsonNode max) {
        return value >= min.asInt(0) && value <= max.asInt(Integer.MAX_VALUE);
    }

    static String boundedText(String text, int limit) {
        String trimmed = text == null ? "" : text.replaceAll("\\p{Cntrl}", " ").strip();
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, Math.min(limit, trimmed.codePointCount(0, trimmed.length()))));
    }

    static void require(boolean supported) {
        if (!supported) {
            throw McpConfiguration.invalid("工具参数 schema 不兼容，请检查参数类型及约束");
        }
    }
}
