package com.superagent.task;

import com.superagent.api.task.CreateTaskRequest;
import com.superagent.core.task.TaskKind;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Coding only when the creator says so or names a repository; never guessed from words like 实现 or 测试. */
class TaskKindTest {

    private static CreateTaskRequest req(String brief, String repo, String kind) {
        return new CreateTaskRequest("改造写作 skill", brief, null, repo, null, null, null, null, kind);
    }

    @Test
    void generalUnlessTheCreatorSaysCodingOrNamesARepository() {
        assertThat(TaskService.resolveKind(req("实现新的写作规范，构建后测试一遍接口说明", null, null))).isEqualTo(TaskKind.GENERAL);
        assertThat(TaskService.resolveKind(req("x", "git@example.com:a/b.git", null))).isEqualTo(TaskKind.CODING);
        assertThat(TaskService.resolveKind(req("x", null, "coding"))).isEqualTo(TaskKind.CODING);
        assertThat(TaskService.resolveKind(req("x", "repo", "general"))).isEqualTo(TaskKind.GENERAL);
        assertThat(TaskKind.fromStorage("writing")).isEqualTo(TaskKind.GENERAL); // a retired kind on an old row
    }

    @Test
    void articleIsAKindToolsAcceptWhileTheRetiredWritingKindIsNotPickedUpByItsFlow() {
        com.fasterxml.jackson.databind.node.ObjectNode args = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        assertThat(TaskKinds.require(args.put("kind", "article"))).isEqualTo("article");
        assertThat(TaskKinds.label("article")).isEqualTo("写作");
        assertThat(TaskService.resolveKind(req("写一篇公众号文章", null, "article"))).isEqualTo(TaskKind.ARTICLE);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> TaskKinds.require(args.put("kind", "writing")))
                .isInstanceOf(com.superagent.runtime.mcp.McpToolException.class);
        // Harnesses are looked up by the stored flow name: an old writing row never reaches the article flow.
        assertThat(new com.superagent.task.harness.article.ArticleHarness().kind()).isEqualTo("article").isNotEqualTo("writing");
    }

    @Test
    void writingIsChosenAsAWorkTypeAndTheOldGenreStillTravelsIfGiven() {
        com.fasterxml.jackson.databind.node.ObjectNode args = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        assertThat(TaskKinds.genre(args)).isNull();
        assertThat(TaskKinds.genre(args.put("genre", " 技术方案 "))).isEqualTo("技术方案"); // an older caller's kind=article
        assertThat(TaskKinds.genre(args.put("kind", "worktype").put("work_type", "写技术方案"))).isEqualTo("写技术方案");
        assertThat(TaskKinds.DESCRIPTION).contains("worktype_list", "写技术方案", "general = 以上都对不上").doesNotContain("article =");
        com.superagent.task.TaskMcpTools tools = new com.superagent.task.TaskMcpTools(null);
        assertThat(tools.tools()).anySatisfy(t -> assertThat(t.path("inputSchema").path("properties").has("work_type")).isTrue())
                .noneSatisfy(t -> assertThat(t.path("name").asText()).isEqualTo("article_genres"));
        assertThat(com.superagent.skills.WorkTypeSeeds.forGenre("技术方案")).isEqualTo("写技术方案");
        assertThat(com.superagent.skills.WorkTypeSeeds.forGenre("通用长文")).isEqualTo("写长文");
        assertThat(com.superagent.skills.WorkTypeSeeds.forGenre("公司自建的文体")).isNull(); // keeps the writing flow
    }
}
