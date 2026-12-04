package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.runtime.mcp.McpClient;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes a project's requirements through a mapping: fills the arguments, checks them against the tool's
 * schema, calls only the tools the mapping names, and reads the answer with JSONPath. No model is involved here.
 */
@Component
public class MappingRunner {

    /** One project's board never shows more than this. */
    public static final int MAX_ITEMS = 500;

    private final McpClient mcp;
    private final ObjectMapper json = new ObjectMapper();

    public MappingRunner(McpClient mcp) {
        this.mcp = mcp;
    }

    /** One record as the other side has it, plus how we read its status and priority. */
    public record ExternalRequirement(String key, String title, String description, String statusExternal,
                                      RequirementStatus status, RequirementPriority priority) {
    }

    /** One of the other side's projects, for a project to be bound to. */
    public record ExternalProject(String key, String name) {
    }

    /**
     * Every requirement of one external project. {@code schemas} are the tools' inputSchemas by tool name, as
     * {@code tools/list} returned them; a tool without one is called without a check.
     */
    public List<ExternalRequirement> list(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                          String project, Duration timeout) throws IOException {
        return collect(spec, mapping, schemas, project, MAX_ITEMS, timeout);
    }

    /** The first few, for an administrator's trial before confirming a mapping. */
    public List<ExternalRequirement> trial(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                           String project, int limit, Duration timeout) throws IOException {
        return collect(spec, mapping, schemas, project, Math.max(1, limit), timeout);
    }

    private List<ExternalRequirement> collect(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                              String project, int limit, Duration timeout) throws IOException {
        mapping.checkRequired();
        ToolMapping.MappingOp op = mapping.op(ToolMapping.LIST);
        JsonNode schema = schemas == null ? null : schemas.get(op.tool());
        boolean paged = op.next() != null && usesOffset(op.args());

        List<ExternalRequirement> all = new ArrayList<>();
        int offset = 0;
        while (true) {
            Map<String, JsonNode> values = new HashMap<>();
            values.put("project", TextNode.valueOf(project == null ? "" : project));
            values.put("offset", IntNode.valueOf(offset));
            ObjectNode args = ParamTemplate.render(op.args(), values);
            SchemaCheck.check(schema, args);
            JsonNode answer = fetch(spec, op.tool(), args, timeout);

            List<JsonNode> page = op.items() == null ? List.of(answer) : MiniJsonPath.values(answer, op.items());
            for (JsonNode item : page) {
                if (all.size() >= limit) {
                    break;
                }
                all.add(read(mapping, op, item));
            }
            if (all.size() >= limit || page.isEmpty() || !paged) {
                break;
            }
            int next = nextOffset(op.next(), answer, offset, page.size());
            if (next <= offset) {
                break; // the other side stopped moving; asking again would repeat the same page
            }
            if (untilReached(op.next(), answer, next)) {
                break;
            }
            offset = next;
        }
        return all;
    }

    /** One requirement by its key in the other side. */
    public ExternalRequirement get(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                   String key, Duration timeout) throws IOException {
        mapping.checkRequired();
        ToolMapping.MappingOp op = mapping.op(ToolMapping.GET);
        Map<String, JsonNode> values = new HashMap<>();
        values.put("key", TextNode.valueOf(key == null ? "" : key));
        ObjectNode args = ParamTemplate.render(op.args(), values);
        SchemaCheck.check(schemas == null ? null : schemas.get(op.tool()), args);
        return read(mapping, op, fetch(spec, op.tool(), args, timeout));
    }

    /** The other side's projects, where the mapping has a tool for them. */
    public List<ExternalProject> projects(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                          Duration timeout) throws IOException {
        return named(spec, mapping.op(ToolMapping.PROJECTS), schemas, Map.of(), timeout).stream()
                .map(n -> new ExternalProject(n[0], n[1])).toList();
    }

    /** The other side's status words, where the mapping has a tool for them. */
    public List<String> statuses(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas,
                                 Duration timeout) throws IOException {
        return named(spec, mapping.op(ToolMapping.STATUSES), schemas, Map.of(), timeout).stream()
                .map(n -> n[0]).toList();
    }

    /** Creates it there and returns the key it was given. */
    public String create(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas, String project,
                         String title, String description, String priorityExternal, Duration timeout) throws IOException {
        ToolMapping.MappingOp op = mapping.op(ToolMapping.CREATE);
        Map<String, JsonNode> values = writeValues(null, title, description, priorityExternal, project);
        JsonNode answer = send(spec, op, schemas, values, timeout);
        String path = op.returns().get("key");
        if (path == null) {
            throw new MappingException("对照表的 create 没写新编号在哪（returns.key）");
        }
        JsonNode key = MiniJsonPath.first(answer, path);
        if (key.isMissingNode() || key.isNull() || key.asText().isBlank()) {
            throw new MappingException("创建后没拿到新编号：" + path);
        }
        return key.asText();
    }

    public void update(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas, String key,
                       String title, String description, String priorityExternal, Duration timeout) throws IOException {
        ToolMapping.MappingOp op = mapping.op(ToolMapping.UPDATE);
        send(spec, op, schemas, writeValues(key, title, description, priorityExternal, null), timeout);
    }

    public void transition(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas, String key,
                           String statusExternal, Duration timeout) throws IOException {
        ToolMapping.MappingOp op = mapping.op(ToolMapping.TRANSITION);
        Map<String, JsonNode> values = new HashMap<>();
        values.put("key", TextNode.valueOf(key == null ? "" : key));
        if (statusExternal != null) {
            values.put("statusExternal", TextNode.valueOf(statusExternal));
        }
        send(spec, op, schemas, values, timeout);
    }

    public void comment(McpServerSpec spec, ToolMapping mapping, Map<String, JsonNode> schemas, String key,
                        String note, Duration timeout) throws IOException {
        ToolMapping.MappingOp op = mapping.op(ToolMapping.COMMENT);
        Map<String, JsonNode> values = new HashMap<>();
        values.put("key", TextNode.valueOf(key == null ? "" : key));
        values.put("note", TextNode.valueOf(note == null ? "" : note));
        send(spec, op, schemas, values, timeout);
    }

    private Map<String, JsonNode> writeValues(String key, String title, String description, String priorityExternal,
                                              String project) {
        Map<String, JsonNode> values = new HashMap<>();
        if (key != null) {
            values.put("key", TextNode.valueOf(key));
        }
        if (project != null) {
            values.put("project", TextNode.valueOf(project));
        }
        if (title != null) {
            values.put("title", TextNode.valueOf(title));
        }
        if (description != null) {
            values.put("description", TextNode.valueOf(description));
        }
        if (priorityExternal != null) {
            values.put("priorityExternal", TextNode.valueOf(priorityExternal));
        }
        return values;
    }

    private JsonNode send(McpServerSpec spec, ToolMapping.MappingOp op, Map<String, JsonNode> schemas,
                          Map<String, JsonNode> values, Duration timeout) throws IOException {
        ObjectNode args = ParamTemplate.render(op.args(), values);
        SchemaCheck.check(schemas == null ? null : schemas.get(op.tool()), args);
        return call(spec, op.tool(), args, timeout);
    }

    /** The other side's name/key pairs: one string per item, or a record with key/name fields. */
    private List<String[]> named(McpServerSpec spec, ToolMapping.MappingOp op, Map<String, JsonNode> schemas,
                                 Map<String, JsonNode> values, Duration timeout) throws IOException {
        ObjectNode args = ParamTemplate.render(op.args(), values);
        SchemaCheck.check(schemas == null ? null : schemas.get(op.tool()), args);
        JsonNode answer = fetch(spec, op.tool(), args, timeout);
        List<JsonNode> items = op.items() == null ? List.of(answer) : MiniJsonPath.values(answer, op.items());
        List<String[]> out = new ArrayList<>();
        for (JsonNode item : items) {
            if (item.isValueNode()) {
                out.add(new String[]{item.asText(), item.asText()});
                continue;
            }
            String key = field(op, item, "key");
            String name = field(op, item, "name");
            if (key == null && name == null) {
                continue;
            }
            out.add(new String[]{key == null ? name : key, name == null ? key : name});
        }
        return out;
    }

    private int nextOffset(ToolMapping.Next next, JsonNode answer, int offset, int pageSize) {
        JsonNode fromAnswer = next.offset() == null ? null : MiniJsonPath.first(answer, next.offset());
        if (fromAnswer != null && fromAnswer.isIntegralNumber()) {
            return fromAnswer.asInt();
        }
        return offset + pageSize;
    }

    private boolean untilReached(ToolMapping.Next next, JsonNode answer, int nextOffset) {
        if (next.until() == null) {
            return false;
        }
        JsonNode total = MiniJsonPath.first(answer, next.until());
        return total.isNumber() && nextOffset >= total.asInt();
    }

    private static boolean usesOffset(JsonNode args) {
        return args != null && args.toString().contains("{{offset}}");
    }

    private ExternalRequirement read(ToolMapping mapping, ToolMapping.MappingOp op, JsonNode item) {
        String status = field(op, item, "status");
        String priority = field(op, item, "priority");
        return new ExternalRequirement(field(op, item, "key"), field(op, item, "title"),
                field(op, item, "description"), status, mapping.status(status), mapping.priority(priority));
    }

    private static String field(ToolMapping.MappingOp op, JsonNode item, String name) {
        String path = op.fields().get(name);
        if (path == null) {
            return null;
        }
        JsonNode value = MiniJsonPath.first(item, path);
        if (value.isMissingNode() || value.isNull() || !value.isValueNode()) {
            return null;
        }
        return value.asText();
    }

    private JsonNode call(McpServerSpec spec, String tool, JsonNode args, Duration timeout) throws IOException {
        McpClient.ToolCallResult result = mcp.callTool(spec, tool, args, timeout);
        return result.structured() ? result.structuredContent() : text(result, tool);
    }

    private JsonNode fetch(McpServerSpec spec, String tool, JsonNode args, Duration timeout) throws IOException {
        return call(spec, tool, args, timeout);
    }

    private JsonNode text(McpClient.ToolCallResult result, String tool) {
        String text = result.text();
        if (text != null && !text.isBlank()) {
            try {
                JsonNode parsed = json.readTree(text);
                if (parsed != null) {
                    return parsed;
                }
            } catch (IOException ignored) {
                // fall through: prose is not something a mapping can read
            }
        }
        throw new MappingException("工具 " + tool + " 的返回不是结构化数据，不能接入");
    }
}
