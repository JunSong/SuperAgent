package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fills an argument template: {@code {{project}}} and the other fields we know, everything else fixed. A placeholder
 * we do not know is an error, never silently left in place. A field whose whole value is an optional placeholder with
 * no value (an external priority the table doesn't define, say) is left out rather than sent empty.
 */
public final class ParamTemplate {

    public static final Set<String> ALLOWED = Set.of("project", "key", "title", "description", "statusExternal",
            "priorityExternal", "offset", "note");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}]*?)\\s*}}");

    private ParamTemplate() {
    }

    public static ObjectNode render(JsonNode template, Map<String, JsonNode> values) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        if (template == null || !template.isObject()) {
            return out;
        }
        template.fields().forEachRemaining(e -> {
            JsonNode rendered = renderNode(e.getValue(), values);
            if (rendered != null) {
                out.set(e.getKey(), rendered);
            }
        });
        return out;
    }

    private static JsonNode renderNode(JsonNode node, Map<String, JsonNode> values) {
        if (node.isTextual()) {
            String text = node.asText();
            Matcher whole = PLACEHOLDER.matcher(text);
            if (whole.matches()) {
                String name = whole.group(1);
                requireAllowed(name);
                return values.get(name); // keeps the value's type: an offset stays a number; absent → field left out
            }
            return TextNode.valueOf(renderText(text, values));
        }
        if (node.isObject()) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            node.fields().forEachRemaining(e -> {
                JsonNode rendered = renderNode(e.getValue(), values);
                if (rendered != null) {
                    object.set(e.getKey(), rendered);
                }
            });
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> {
                JsonNode rendered = renderNode(item, values);
                if (rendered != null) {
                    array.add(rendered);
                }
            });
            return array;
        }
        return node; // numbers, booleans and nulls are fixed values
    }

    static String renderText(String text, Map<String, JsonNode> values) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(text, last, m.start());
            JsonNode value = placeholder(m.group(1), values);
            out.append(value == null || value.isNull() ? "" : value.asText());
            last = m.end();
        }
        out.append(text.substring(last));
        String rendered = out.toString();
        if (rendered.contains("{{") || rendered.contains("}}")) {
            throw new MappingException("参数模板里的占位符没有写完整：" + text);
        }
        return rendered;
    }

    private static JsonNode placeholder(String name, Map<String, JsonNode> values) {
        requireAllowed(name);
        return values.get(name);
    }

    private static void requireAllowed(String name) {
        if (!ALLOWED.contains(name)) {
            throw new MappingException("参数模板里有未知占位符 {{" + name + "}}");
        }
    }
}
