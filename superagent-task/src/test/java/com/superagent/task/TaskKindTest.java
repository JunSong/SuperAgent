package com.superagent.task;

import com.superagent.api.task.CreateTaskRequest;
import com.superagent.task.plugin.DemoFlow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A plugin's kind only when the creator names it or the plugin claims what was given; never guessed from words. */
class TaskKindTest {

    private static CreateTaskRequest req(String brief, String repo, String kind) {
        return new CreateTaskRequest("改造写作 skill", brief, null, repo, null, null, null, null, kind);
    }

    @Test
    void generalUnlessTheCreatorNamesAKindOrAPluginClaimsTheTask() {
        List<com.superagent.plugin.api.TaskHarness> plugins = List.of(new DemoFlow());
        assertThat(TaskService.resolveKind(req("实现新的写作规范，构建后测试一遍接口说明", null, null), plugins)).isEqualTo("general");
        assertThat(TaskService.resolveKind(req("x", "git@example.com:a/b.git", null), plugins)).isEqualTo("demo");
        assertThat(TaskService.resolveKind(req("x", null, "demo"), plugins)).isEqualTo("demo");
        assertThat(TaskService.resolveKind(req("x", "repo", "general"), plugins)).isEqualTo("general");
        assertThat(TaskService.resolveKind(req("x", null, "writing"), plugins)).isEqualTo("general"); // a retired kind
        assertThat(TaskService.resolveKind(req("x", "repo", null), List.of())).isEqualTo("general"); // no plugin claims it
    }

    @Test
    void theKindsToolsOfferComeFromThePluginsThenWorkTypesThenGeneral() {
        TaskKinds kinds = new TaskKinds(List.of(new DemoFlow()));
        com.fasterxml.jackson.databind.node.ObjectNode args = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        assertThat(kinds.description()).contains("demo = 演示用的插件任务", "worktype_list", "general = 以上都对不上");
        assertThat(kinds.require(args.put("kind", " Demo "))).isEqualTo("demo");
        assertThat(kinds.label("demo")).isEqualTo("演示");
        assertThatThrownBy(() -> kinds.require(args.put("kind", "article"))).hasMessageContaining("demo、worktype 或 general");
        assertThat(TaskKinds.core().description()).doesNotContain("demo");

        assertThat(TaskKinds.genre(args.put("kind", "general").put("genre", " 技术方案 "))).isNull(); // only a work type task names one
        assertThat(TaskKinds.genre(args.put("kind", "worktype").put("work_type", "写技术方案"))).isEqualTo("写技术方案");
        TaskMcpTools tools = new TaskMcpTools(null);
        assertThat(tools.tools()).anySatisfy(t -> assertThat(t.path("inputSchema").path("properties").has("work_type")).isTrue());
    }
}
