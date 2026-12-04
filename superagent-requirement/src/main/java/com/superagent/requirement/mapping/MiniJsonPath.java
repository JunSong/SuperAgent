package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The smallest useful JSONPath: {@code $}, {@code .name}, {@code .*}, {@code [*]} and {@code [0]}. Values only —
 * filters, recursive descent, functions and anything else that could run are refused rather than guessed at.
 */
public final class MiniJsonPath {

    private sealed interface Step permits Field, Index, All {
    }

    private record Field(String name) implements Step {
    }

    private record Index(int index) implements Step {
    }

    private record All() implements Step {
    }

    private MiniJsonPath() {
    }

    public static List<JsonNode> values(JsonNode root, String path) {
        List<JsonNode> current = List.of(root);
        for (Step step : parse(path)) {
            List<JsonNode> next = new ArrayList<>();
            for (JsonNode node : current) {
                switch (step) {
                    case Field f -> {
                        if (node.isObject() && node.has(f.name())) {
                            next.add(node.get(f.name()));
                        }
                    }
                    case Index i -> {
                        if (!node.isArray()) {
                            throw new MappingException("JSONPath " + path + " 里 " + node.getNodeType()
                                    + " 不是数组，取不了下标");
                        }
                        if (i.index() < node.size()) {
                            next.add(node.get(i.index()));
                        }
                    }
                    case All a -> {
                        if (!node.isArray()) {
                            throw new MappingException("JSONPath " + path + " 里 " + node.getNodeType()
                                    + " 不是数组，取不了全部元素");
                        }
                        node.forEach(next::add);
                    }
                }
            }
            current = next;
        }
        return current;
    }

    /** The first value, or a missing node when the path leads nowhere. */
    public static JsonNode first(JsonNode root, String path) {
        List<JsonNode> found = values(root, path);
        return found.isEmpty() ? MissingNode.getInstance() : found.get(0);
    }

    private static List<Step> parse(String path) {
        if (path == null || path.isBlank()) {
            throw new MappingException("JSONPath 是空的");
        }
        String p = path.strip();
        if (!p.startsWith("$")) {
            throw new MappingException("JSONPath 必须以 $ 开头：" + path);
        }
        List<Step> steps = new ArrayList<>();
        int i = 1;
        while (i < p.length()) {
            char c = p.charAt(i);
            if (c == '.') {
                int end = i + 1;
                while (end < p.length() && p.charAt(end) != '.' && p.charAt(end) != '[') {
                    end++;
                }
                String name = p.substring(i + 1, end);
                if (name.equals("*")) {
                    steps.add(new All());
                } else if (name.matches("[\\p{L}\\p{N}_\\-]+")) {
                    steps.add(new Field(name));
                } else {
                    throw new MappingException("JSONPath 只支持取值，不支持：" + path);
                }
                i = end;
            } else if (c == '[') {
                int end = p.indexOf(']', i);
                if (end < 0) {
                    throw new MappingException("JSONPath 的方括号没有闭合：" + path);
                }
                String inner = p.substring(i + 1, end).strip();
                if (inner.equals("*")) {
                    steps.add(new All());
                } else if (inner.matches("\\d+")) {
                    steps.add(new Index(Integer.parseInt(inner)));
                } else {
                    throw new MappingException("JSONPath 只支持取值，不支持：" + path);
                }
                i = end + 1;
            } else {
                throw new MappingException("JSONPath 只支持取值，不支持：" + path);
            }
        }
        return steps;
    }
}
