package com.superagent.requirement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.requirement.mapping.RequirementMappingAdvisor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A Jira-shaped MCP server for tests, speaking the JSON-RPC a real one does: initialize, tools/list, tools/call.
 * {@code CHANGED} grows jira_search's inputSchema, {@code DROP_GET} leaves jira_get out, {@code PROSE} answers
 * with text only. Calls and the Authorization header they arrived with are recorded for assertions.
 */
final class FakeJiraMcp {

    enum Mode { JIRA, CHANGED, DROP_GET, PROSE, ARGS_REJECTED }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String[][] ISSUES = {
            {"EXT-1", "登录失败的提示不清楚", "复现步骤：密码错误时只显示「出错了」。", "In Progress", "High"},
            {"EXT-2", "导出报表太慢", "十万行以上的报表要等两分钟。", "To Do", "Low"},
            {"EXT-3", "移动端布局错位", "iOS 上表头压住了第一行。", "Blocked", "High"},
    };

    private final int issueCount;
    volatile Mode mode;
    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());

    FakeJiraMcp(Mode mode) {
        this(mode, ISSUES.length);
    }

    FakeJiraMcp(Mode mode, int issueCount) {
        this.mode = mode;
        this.issueCount = issueCount;
    }

    /** The answer to one JSON-RPC message, or null for a notification. */
    String handle(String body, String authorization) {
        try {
            JsonNode request = JSON.readTree(body);
            JsonNode id = request.get("id");
            if (id == null || id.isNull()) {
                return null;
            }
            String method = request.path("method").asText();
            return switch (method) {
                case "initialize" -> ok(id, JSON.createObjectNode()
                        .put("protocolVersion", "2025-06-18")
                        .<ObjectNode>set("capabilities", JSON.createObjectNode().set("tools", JSON.createObjectNode()))
                        .<ObjectNode>set("serverInfo", JSON.createObjectNode().put("name", "fake-jira").put("version", "1")));
                case "tools/list" -> ok(id, toolList());
                case "tools/call" -> call(id, request.path("params"), authorization);
                default -> ok(id, JSON.createObjectNode());
            };
        } catch (Exception e) {
            throw new IllegalStateException("fake MCP could not answer: " + e.getMessage(), e);
        }
    }

    List<JsonNode> tools() {
        List<JsonNode> out = new ArrayList<>();
        out.add(tool("jira_search", "Search issues", "Search issues with JQL", true, false,
                "jql", "startAt", "maxResults"));
        if (mode != Mode.DROP_GET) {
            out.add(tool("jira_get", "Get issue", "Read one issue by its key", true, false, "key"));
        }
        out.add(tool("jira_projects", "List projects", "The projects this account can see", true, false));
        out.add(tool("jira_create", "Create issue", "Create an issue", false, false,
                "project", "summary", "description", "priority"));
        out.add(tool("jira_update", "Update issue", "Change an issue's summary or description", false, false,
                "key", "summary", "description", "priority"));
        out.add(tool("jira_transition", "Transition issue", "Move an issue to another status", false, false,
                "key", "status"));
        out.add(tool("jira_delete_issue", "Delete issue", "Delete an issue permanently", false, true, "key"));
        return out;
    }

    /** The hash a confirmed mapping would carry for this server's usable tools. */
    String toolsHash() {
        List<JsonNode> usable = tools().stream().filter(t -> !RequirementMappingAdvisor.destructive(t)).toList();
        return RequirementMappingAdvisor.toolsHash(usable);
    }

    private JsonNode toolList() {
        ArrayNode list = JSON.createArrayNode();
        tools().forEach(list::add);
        return JSON.createObjectNode().set("tools", list);
    }

    private String call(JsonNode id, JsonNode params, String authorization) {
        String name = params.path("name").asText();
        JsonNode args = params.path("arguments");
        calls.add(name);
        authorizations.add(authorization == null ? "" : authorization);
        if (mode == Mode.PROSE) {
            ObjectNode text = JSON.createObjectNode().put("type", "text").put("text", "这里是说明文字，没有结构化数据。");
            return ok(id, JSON.createObjectNode().<ObjectNode>set("content", JSON.createArrayNode().add(text)));
        }
        if (mode == Mode.ARGS_REJECTED) {
            ObjectNode text = JSON.createObjectNode().put("type", "text").put("text", "Bad request: 参数 jql 不是有效的 JQL");
            return ok(id, JSON.createObjectNode().put("isError", true)
                    .<ObjectNode>set("content", JSON.createArrayNode().add(text)));
        }
        JsonNode structured = switch (name) {
            case "jira_search" -> search();
            case "jira_get" -> issue(args.path("key").asText());
            case "jira_projects" -> projects();
            case "jira_create" -> JSON.createObjectNode().put("key", "EXT-9");
            default -> JSON.createObjectNode().put("ok", true);
        };
        return ok(id, JSON.createObjectNode().<ObjectNode>set("structuredContent", structured));
    }

    private JsonNode search() {
        ArrayNode issues = JSON.createArrayNode();
        for (String[] row : rows()) {
            issues.add(issueNode(row));
        }
        return JSON.createObjectNode().<ObjectNode>set("issues", issues)
                .put("total", issueCount).put("nextStart", issueCount);
    }

    private JsonNode issue(String key) {
        if ("EXT-9".equals(key)) {
            return issueNode(new String[]{"EXT-9", "从 SuperAgent 新建的需求", "由外部需求来源新建", "To Do", "High"});
        }
        for (String[] row : rows()) {
            if (row[0].equals(key)) {
                return issueNode(row);
            }
        }
        return JSON.createObjectNode().put("key", key);
    }

    /** The first few as written above, and more of the same shape when more are asked for. */
    private List<String[]> rows() {
        String[] statuses = {"In Progress", "To Do", "Blocked"};
        String[] priorities = {"High", "Low"};
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < issueCount; i++) {
            out.add(i < ISSUES.length ? ISSUES[i]
                    : new String[]{"EXT-" + (i + 1), "问题 " + (i + 1), "外部系统里的第 " + (i + 1) + " 条",
                    statuses[i % statuses.length], priorities[i % priorities.length]});
        }
        return out;
    }

    private JsonNode issueNode(String[] row) {
        return JSON.createObjectNode().put("key", row[0]).<ObjectNode>set("fields", JSON.createObjectNode()
                .put("summary", row[1]).put("description", row[2])
                .<ObjectNode>set("status", JSON.createObjectNode().put("name", row[3]))
                .<ObjectNode>set("priority", JSON.createObjectNode().put("name", row[4])));
    }

    private JsonNode projects() {
        ArrayNode list = JSON.createArrayNode();
        for (Map.Entry<String, String> e : Map.of("PAY", "Payments", "OPS", "Operations").entrySet()) {
            list.add(JSON.createObjectNode().put("key", e.getKey()).put("name", e.getValue()));
        }
        return JSON.createObjectNode().<ObjectNode>set("projects", list);
    }

    private JsonNode tool(String name, String title, String description, boolean readOnly, boolean destructive,
                          String... args) {
        ObjectNode properties = JSON.createObjectNode();
        ObjectNode required = JSON.createObjectNode();
        ArrayNode fields = JSON.createArrayNode();
        for (String arg : args) {
            boolean number = "startAt".equals(arg) || "maxResults".equals(arg);
            properties.<ObjectNode>set(arg, JSON.createObjectNode().put("type", number ? "integer" : "string"));
            fields.add(arg);
        }
        if (mode == Mode.CHANGED && "jira_search".equals(name)) {
            properties.<ObjectNode>set("expand", JSON.createObjectNode().put("type", "string"));
        }
        ObjectNode schema = JSON.createObjectNode().put("type", "object").set("properties", properties);
        if (fields.size() > 0) {
            schema.set("required", fields);
        }
        return JSON.createObjectNode().put("name", name).put("title", title).put("description", description)
                .<ObjectNode>set("inputSchema", schema)
                .<ObjectNode>set("annotations", JSON.createObjectNode()
                        .put("readOnlyHint", readOnly).put("destructiveHint", destructive));
    }

    private static String ok(JsonNode id, JsonNode result) {
        try {
            ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0").set("id", id);
            response.set("result", result);
            return JSON.writeValueAsString(response);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
