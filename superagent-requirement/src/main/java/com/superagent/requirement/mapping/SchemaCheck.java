package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Map;

/**
 * Checks filled arguments against a tool's {@code inputSchema}: the fields it requires are there, and every field we
 * send has the type it declares. Deliberately small — enough to keep a malformed request from being sent.
 */
public final class SchemaCheck {

    private SchemaCheck() {
    }

    public static void check(JsonNode schema, JsonNode args) {
        if (schema == null || !schema.isObject() || schema.isEmpty()) {
            return;
        }
        checkObject(schema, args, "");
    }

    private static void checkObject(JsonNode schema, JsonNode args, String prefix) {
        if (args == null || !args.isObject()) {
            return;
        }
        for (JsonNode required : schema.path("required")) {
            String name = required.asText();
            if (!args.hasNonNull(name)) {
                throw new MappingException("参数缺少必填字段 " + prefix + name);
            }
        }
        JsonNode properties = schema.path("properties");
        Iterator<Map.Entry<String, JsonNode>> fields = args.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode declared = properties.path(field.getKey());
            if (!declared.isObject()) {
                continue;
            }
            checkValue(declared, field.getValue(), prefix + field.getKey());
        }
    }

    private static void checkValue(JsonNode declared, JsonNode value, String name) {
        JsonNode type = declared.path("type");
        if (type.isTextual() && !matches(type.asText(), value)) {
            throw new MappingException("参数 " + name + " 应为 " + type.asText() + "，实际是 " + actual(value));
        }
        if (type.isArray()) {
            for (JsonNode one : type) {
                if (matches(one.asText(), value)) {
                    return;
                }
            }
            throw new MappingException("参数 " + name + " 应为 " + type + "，实际是 " + actual(value));
        }
        if (value.isObject() && declared.path("properties").isObject()) {
            checkObject(declared, value, name + ".");
        }
        if (value.isArray() && declared.path("items").isObject()) {
            int i = 0;
            for (JsonNode item : value) {
                checkValue(declared.path("items"), item, name + "[" + i++ + "]");
            }
        }
    }

    private static boolean matches(String type, JsonNode value) {
        return switch (type) {
            case "string" -> value.isTextual();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "null" -> value.isNull();
            default -> true; // a type we do not know is not a reason to refuse
        };
    }

    private static String actual(JsonNode value) {
        if (value.isTextual()) {
            return "string";
        }
        if (value.isIntegralNumber()) {
            return "integer";
        }
        if (value.isNumber()) {
            return "number";
        }
        if (value.isBoolean()) {
            return "boolean";
        }
        if (value.isObject()) {
            return "object";
        }
        if (value.isArray()) {
            return "array";
        }
        return value.getNodeType().name().toLowerCase();
    }
}
