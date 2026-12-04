package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementStatus;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * How one external tool family is read and written: which tool each of our operations calls, how its arguments are
 * filled, where in its answer each field lives. One JSON, read and written whole.
 */
public record ToolMapping(
        String toolsHash,
        Map<String, MappingOp> ops,
        Map<String, String> statusMap,
        Map<String, String> statusBack,
        Map<String, String> priorityMap) {

    public static final String LIST = "list";
    public static final String GET = "get";
    public static final String PROJECTS = "projects";
    public static final String STATUSES = "statuses";
    public static final String CREATE = "create";
    public static final String UPDATE = "update";
    public static final String TRANSITION = "transition";
    public static final String COMMENT = "comment";

    static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public ToolMapping {
        ops = ops == null ? Map.of() : Map.copyOf(ops);
        statusMap = statusMap == null ? Map.of() : Map.copyOf(statusMap);
        statusBack = statusBack == null ? Map.of() : Map.copyOf(statusBack);
        priorityMap = priorityMap == null ? Map.of() : Map.copyOf(priorityMap);
    }

    /**
     * One operation. {@code args} is the argument template, {@code items} where the list of records is,
     * {@code fields} where each of ours is in a record, {@code next} how to page, {@code returns} where a write's
     * answer carries the new key.
     */
    public record MappingOp(String tool, JsonNode args, String items, Map<String, String> fields,
                            Next next, Map<String, String> returns) {
        public MappingOp {
            fields = fields == null ? Map.of() : Map.copyOf(fields);
            returns = returns == null ? Map.of() : Map.copyOf(returns);
        }
    }

    /** {@code offset}: where the answer carries the next offset; {@code until}: where it carries the total. */
    public record Next(String offset, String until) {
    }

    public static ToolMapping read(String text) {
        try {
            ToolMapping mapping = JSON.readValue(text, ToolMapping.class);
            if (mapping == null) {
                throw new MappingException("对照表是空的");
            }
            return mapping;
        } catch (IOException e) {
            throw new MappingException("对照表不是合法的 JSON：" + e.getMessage());
        }
    }

    public String write() {
        try {
            return JSON.writeValueAsString(this);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Neither a board nor a detail view can work without these two. */
    public void checkRequired() {
        for (String name : new String[]{LIST, GET}) {
            MappingOp op = ops.get(name);
            if (op == null || op.tool() == null || op.tool().isBlank()) {
                throw new MappingException("对照表缺少必需操作 " + name + "，不能接入");
            }
        }
    }

    public MappingOp op(String name) {
        MappingOp op = ops.get(name);
        if (op == null || op.tool() == null || op.tool().isBlank()) {
            throw new MappingException("对照表缺少必需操作 " + name + "，不能接入");
        }
        return op;
    }

    /** Whether this optional operation is mapped (list and get are always checked by {@link #checkRequired()}). */
    public boolean has(String name) {
        MappingOp op = ops.get(name);
        return op != null && op.tool() != null && !op.tool().isBlank();
    }

    /** The other side's status word as ours; an unknown one counts as not started, so one odd value never blocks the board. */
    public RequirementStatus status(String external) {
        String ours = external == null ? null : statusMap.get(external);
        if (ours == null) {
            return RequirementStatus.TODO;
        }
        return switch (ours.toLowerCase(Locale.ROOT)) {
            case "doing" -> RequirementStatus.DOING;
            case "done" -> RequirementStatus.DONE;
            case "parked" -> RequirementStatus.PARKED;
            default -> RequirementStatus.TODO;
        };
    }

    /** Ours as the other side's word to write, preferring {@code statusBack}; unknown when the table has no entry. */
    public String statusExternal(RequirementStatus ours) {
        String back = statusBack.get(ours.name().toLowerCase(Locale.ROOT));
        if (back != null) {
            return back;
        }
        for (Map.Entry<String, String> e : statusMap.entrySet()) {
            if (e.getValue().equalsIgnoreCase(ours.name())) {
                return e.getKey();
            }
        }
        return null;
    }

    public RequirementPriority priority(String external) {
        String ours = external == null ? null : priorityMap.get(external);
        if (ours == null) {
            return RequirementPriority.NORMAL;
        }
        return switch (ours.toLowerCase(Locale.ROOT)) {
            case "high" -> RequirementPriority.HIGH;
            case "low" -> RequirementPriority.LOW;
            default -> RequirementPriority.NORMAL;
        };
    }

    public String priorityExternal(RequirementPriority ours) {
        for (Map.Entry<String, String> e : priorityMap.entrySet()) {
            if (e.getValue().equalsIgnoreCase(ours.name())) {
                return e.getKey();
            }
        }
        return null;
    }

    /** A copy with some operations removed, keeping everything else. */
    ToolMapping without(java.util.Set<String> opNames) {
        Map<String, MappingOp> kept = new LinkedHashMap<>(ops);
        opNames.forEach(kept::remove);
        return new ToolMapping(toolsHash, kept, statusMap, statusBack, priorityMap);
    }
}
