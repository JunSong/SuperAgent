package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.runtime.mcp.McpClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reading a project's requirements through a mapping: templates, the schema check, JSONPath, paging, the maps. */
class MappingRunnerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final McpServerSpec SPEC = new McpServerSpec("ext", ConnectorTransport.HTTP, "http://localhost",
            Map.of(), null, null, null);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final FakeMcp mcp = new FakeMcp();
    private final MappingRunner runner = new MappingRunner(mcp);

    private static final String MAPPING = """
            {
              "toolsHash": "abc",
              "ops": {
                "list": { "tool": "issues.search",
                          "args": { "project": "{{project}}", "startAt": "{{offset}}", "maxResults": 100,
                                    "orderBy": "project = {{project}} ORDER BY updated DESC" },
                          "items": "$.issues[*]",
                          "fields": { "key": "$.key", "title": "$.fields.summary", "status": "$.fields.status.name",
                                      "priority": "$.fields.priority.name", "description": "$.fields.description" },
                          "next": { "offset": "$.nextStart", "until": "$.total" } },
                "get": { "tool": "issues.get", "args": { "key": "{{key}}" },
                         "fields": { "key": "$.key", "description": "$.fields.description" } }
              },
              "statusMap": { "To Do": "todo", "In Progress": "doing", "Done": "done" },
              "statusBack": { "todo": "To Do", "doing": "In Progress", "done": "Done" },
              "priorityMap": { "Highest": "high", "Lowest": "low" }
            }
            """;

    @Test
    void rendersPlaceholdersAndKeepsFixedValuesTyped() {
        ObjectNode template = JSON.createObjectNode();
        template.put("project", "{{project}}");
        template.put("startAt", "{{offset}}");
        template.put("maxResults", 100);
        template.put("orderBy", "project = {{project}} ORDER BY updated DESC");
        Map<String, JsonNode> values = new HashMap<>();
        values.put("project", JSON.getNodeFactory().textNode("PAY"));
        values.put("offset", JSON.getNodeFactory().numberNode(40));

        ObjectNode args = ParamTemplate.render(template, values);

        assertThat(args.path("project").asText()).isEqualTo("PAY");
        assertThat(args.path("startAt").isIntegralNumber()).isTrue();
        assertThat(args.path("startAt").asInt()).isEqualTo(40);
        assertThat(args.path("maxResults").asInt()).isEqualTo(100);
        assertThat(args.path("orderBy").asText()).isEqualTo("project = PAY ORDER BY updated DESC");
    }

    @Test
    void unknownPlaceholderIsAnError() {
        ObjectNode template = JSON.createObjectNode();
        template.put("owner", "{{owner}}");

        assertThatThrownBy(() -> ParamTemplate.render(template, Map.of()))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("{{owner}}");
    }

    @Test
    void argumentsThatBreakTheSchemaAreNotSent() throws Exception {
        ToolMapping mapping = ToolMapping.read("""
                { "ops": {
                    "list": { "tool": "issues.search", "args": { "other": "{{project}}" }, "items": "$.issues[*]" },
                    "get": { "tool": "issues.get", "args": { "key": "{{key}}" } } } }
                """);
        JsonNode schema = JSON.readTree("""
                { "type": "object", "required": ["project"], "properties": {
                    "project": { "type": "string" }, "startAt": { "type": "integer" } } }
                """);

        assertThatThrownBy(() -> runner.list(SPEC, mapping, Map.of("issues.search", schema), "PAY", TIMEOUT))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("project");
        assertThat(mcp.calls).isEmpty();
    }

    @Test
    void wrongTypeIsRefused() throws Exception {
        ToolMapping mapping = ToolMapping.read("""
                { "ops": {
                    "list": { "tool": "issues.search", "args": { "project": "{{project}}" }, "items": "$.issues[*]" },
                    "get": { "tool": "issues.get", "args": { "key": "{{key}}" } } } }
                """);
        JsonNode schema = JSON.readTree("""
                { "type": "object", "properties": { "project": { "type": "integer" } } }
                """);

        assertThatThrownBy(() -> runner.list(SPEC, mapping, Map.of("issues.search", schema), "PAY", TIMEOUT))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("应为 integer");
    }

    @Test
    void jsonPathReadsFieldsWildcardsAndIndexes() throws Exception {
        JsonNode root = JSON.readTree("""
                { "a": { "b": 1, "list": [ { "name": "x" }, { "name": "y" } ] } }
                """);

        assertThat(MiniJsonPath.first(root, "$.a.b").asInt()).isEqualTo(1);
        assertThat(MiniJsonPath.values(root, "$.a.list[*]").size()).isEqualTo(2);
        assertThat(MiniJsonPath.first(root, "$.a.list[1].name").asText()).isEqualTo("y");
        assertThat(MiniJsonPath.first(root, "$.a.list[*].name").asText()).isEqualTo("x");
        assertThat(MiniJsonPath.first(root, "$.a.missing").isMissingNode()).isTrue();
    }

    @Test
    void jsonPathRefusesAnythingThatCouldRun() {
        JsonNode root = JSON.createObjectNode();
        for (String path : List.of("$..a", "$.a[?(@.x == 1)]", "$.a.length()", "$.a[(@.length-1)]", "a.b")) {
            assertThatThrownBy(() -> MiniJsonPath.values(root, path))
                    .as(path)
                    .isInstanceOf(MappingException.class);
        }
    }

    @Test
    void pagesUntilFiveHundredItems() throws Exception {
        mcp.onCall = args -> new McpClient.ToolCallResult(page(args.path("startAt").asInt(), 100, 10_000), null);

        List<MappingRunner.ExternalRequirement> all = runner.list(SPEC, ToolMapping.read(MAPPING), Map.of(), "PAY",
                TIMEOUT);

        assertThat(all).hasSize(MappingRunner.MAX_ITEMS);
        assertThat(all.get(0).key()).isEqualTo("PAY-0");
        assertThat(mcp.calls).hasSize(5);
    }

    @Test
    void stopsWhenTheAnswerSaysTheTotalIsReached() throws Exception {
        mcp.onCall = args -> {
            int offset = args.path("startAt").asInt();
            return new McpClient.ToolCallResult(page(offset, Math.min(100, 150 - offset), 150), null);
        };

        List<MappingRunner.ExternalRequirement> all = runner.list(SPEC, ToolMapping.read(MAPPING), Map.of(), "PAY",
                TIMEOUT);

        assertThat(all).hasSize(150);
        assertThat(mcp.calls).hasSize(2);
    }

    @Test
    void readsOneRequirementByKey() throws Exception {
        mcp.onCall = args -> new McpClient.ToolCallResult(JSON.readTree("""
                { "key": "PAY-7", "fields": { "description": "do it" } }
                """), null);

        MappingRunner.ExternalRequirement one = runner.get(SPEC, ToolMapping.read(MAPPING), Map.of(), "PAY-7",
                TIMEOUT);

        assertThat(one.key()).isEqualTo("PAY-7");
        assertThat(one.description()).isEqualTo("do it");
        assertThat(one.status()).isEqualTo(RequirementStatus.TODO); // the get op maps no status
    }

    @Test
    void statusAndPriorityMapBothWays() {
        ToolMapping mapping = ToolMapping.read(MAPPING);

        assertThat(mapping.status("Done")).isEqualTo(RequirementStatus.DONE);
        assertThat(mapping.status("Some Odd Word")).isEqualTo(RequirementStatus.TODO);
        assertThat(mapping.statusExternal(RequirementStatus.DOING)).isEqualTo("In Progress");
        assertThat(mapping.priority("Highest")).isEqualTo(RequirementPriority.HIGH);
        assertThat(mapping.priority("Unknown")).isEqualTo(RequirementPriority.NORMAL);
        assertThat(mapping.priorityExternal(RequirementPriority.LOW)).isEqualTo("Lowest");
    }

    @Test
    void mappingRoundTripsThroughItsJson() {
        ToolMapping mapping = ToolMapping.read(MAPPING);

        assertThat(ToolMapping.read(mapping.write())).isEqualTo(mapping);
    }

    @Test
    void withoutListOrGetItCannotBeUsed() {
        ToolMapping onlyList = ToolMapping.read("""
                { "ops": { "list": { "tool": "a", "args": {} } } }
                """);

        assertThatThrownBy(onlyList::checkRequired)
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("get");
    }

    @Test
    void proseIsNotSomethingAMappingCanRead() throws Exception {
        mcp.onCall = args -> new McpClient.ToolCallResult(null, "Here are your issues, have a nice day");

        assertThatThrownBy(() -> runner.list(SPEC, ToolMapping.read(MAPPING), Map.of(), "PAY", TIMEOUT))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("不是结构化数据");
    }

    private static JsonNode page(int offset, int size, int total) {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode issues = root.putArray("issues");
        for (int i = offset; i < offset + size; i++) {
            ObjectNode issue = issues.addObject();
            issue.put("key", "PAY-" + i);
            issue.putObject("fields").put("summary", "issue " + i).putObject("status").put("name", "To Do");
        }
        root.put("nextStart", offset + size);
        root.put("total", total);
        return root;
    }

    @FunctionalInterface
    private interface Answer {
        McpClient.ToolCallResult to(JsonNode args) throws IOException;
    }

    /** A server that answers from {@code onCall}; every call it received is kept. */
    private static final class FakeMcp extends McpClient {
        final List<String> calls = new ArrayList<>();
        Answer onCall = args -> {
            throw new IllegalStateException("no answer set");
        };

        @Override
        public ToolCallResult callTool(McpServerSpec spec, String toolName, JsonNode args, Duration timeout)
                throws IOException {
            calls.add(toolName);
            return onCall.to(args);
        }
    }
}
