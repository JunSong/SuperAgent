package com.superagent.requirement.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.usage.UsageContext;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A model proposes the mapping from a tool list; deleting tools never make it in, and what is shaky is flagged. */
class RequirementMappingAdvisorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final FakeModelCall call = new FakeModelCall();
    private final SettingsService settings = new SettingsService(null, null) {
        @Override
        public String agentDefaultModel() {
            return "cheap-model";
        }
    };
    private final RequirementMappingAdvisor advisor = new RequirementMappingAdvisor(call, settings);

    @Test
    void deletingToolsAreLeftOutAndReported() {
        call.answer = answer("""
                { "ops": {
                    "list": { "tool": "search_issues", "args": { "project": "{{project}}" }, "items": "$.issues[*]" },
                    "get": { "tool": "get_issue", "args": { "key": "{{key}}" } } },
                  "statusMap": { "To Do": "todo" }, "statusBack": { "todo": "To Do" },
                  "priorityMap": { "High": "high" } }
                """);

        RequirementMappingAdvisor.Proposal proposal = advisor.propose(tools());

        assertThat(proposal.excluded()).containsExactly("delete_issue");
        assertThat(proposal.mapping().ops().values()).noneMatch(op -> op.tool().equals("delete_issue"));
        assertThat(proposal.mapping().toolsHash()).hasSize(64);
        assertThat(call.prompt).doesNotContain("delete_issue");
        assertThat(call.prompt).contains("search_issues");
    }

    @Test
    void aReadOperationOnAToolThatSaysItIsNotReadOnlyIsWarned() {
        call.answer = answer("""
                { "ops": {
                    "list": { "tool": "search_issues", "args": { "project": "{{project}}" }, "items": "$.issues[*]" },
                    "get": { "tool": "get_issue", "args": { "key": "{{key}}" } } } }
                """);

        RequirementMappingAdvisor.Proposal proposal = advisor.propose(tools());

        assertThat(proposal.warnings()).anyMatch(w -> w.contains("get_issue") && w.contains("readOnlyHint=false"));
        assertThat(proposal.warnings()).noneMatch(w -> w.contains("search_issues"));
    }

    @Test
    void anOperationThatUsesADeletingToolIsDropped() {
        call.answer = answer("""
                { "ops": {
                    "list": { "tool": "delete_issue", "args": { "project": "{{project}}" }, "items": "$.issues[*]" },
                    "get": { "tool": "get_issue", "args": { "key": "{{key}}" } } } }
                """);

        assertThatThrownBy(() -> advisor.propose(tools()))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("list");
    }

    @Test
    void withoutListAndGetThereIsNoMapping() {
        call.answer = answer("""
                { "ops": {
                    "list": { "tool": "search_issues", "args": { "project": "{{project}}" }, "items": "$.issues[*]" } } }
                """);

        assertThatThrownBy(() -> advisor.propose(tools()))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("缺少必需操作 get");
    }

    private static String answer(String json) {
        return "Here is the mapping you asked for:\n```json\n" + json + "\n```";
    }

    private static List<JsonNode> tools() {
        return List.of(
                tool("search_issues", "Search issues in a project", true, false),
                tool("get_issue", "Get one issue", false, false),
                tool("delete_issue", "Delete an issue", true, false));
    }

    private static JsonNode tool(String name, String description, boolean readOnly, boolean destructive) {
        ObjectNode tool = JSON.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        ObjectNode schema = tool.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode annotations = tool.putObject("annotations");
        annotations.put("readOnlyHint", readOnly);
        annotations.put("destructiveHint", destructive);
        return tool;
    }

    /** Answers with {@code answer}, remembering the prompt it was asked. */
    private static final class FakeModelCall extends ModelCall {
        String answer = "";
        String prompt;

        FakeModelCall() {
            super(List.of(), null, null);
        }

        @Override
        public String ask(String model, String prompt, long timeoutSeconds, UsageContext paying) {
            this.prompt = prompt;
            return answer;
        }
    }
}
