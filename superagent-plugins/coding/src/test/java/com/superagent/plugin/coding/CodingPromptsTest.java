package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What a retry tells the model: why it failed last time, and only what is new on a second go at a conflict. */
class CodingPromptsTest {

    private static CodingState state() {
        CodingState s = new CodingState();
        s.baseBranch = "main";
        s.verifyCommands = List.of("mvn -q test");
        s.spec = "## 目标\n加一个字段。\n## 验收标准\n1. 字段在\n## 验证命令\n```\nmvn -q test\n```";
        return s;
    }

    @Test
    void aRetryTellsTheDeveloperWhyTheStepFailedLastTime() {
        assertThat(CodingPrompts.develop(state(), null)).doesNotContain("上一次这一步没有跑完");

        String again = CodingPrompts.develop(state(), "开发 这一步：git add 失败：paths are ignored by .gitignore");
        assertThat(again).contains("上一次这一步没有跑完", "git add 失败", "不是代码写得不对");
    }

    @Test
    void theReviewerFindsTheChangeInTheWorkspaceInsteadOfBeingHandedTheDiff() {
        CodingState s = state();
        s.baseSha = "abc1234";
        s.branch = "agent/5335823f";

        String stat = " src/A.java | 10 +++++-----\n 1 file changed, 5 insertions(+), 5 deletions(-)";
        String first = CodingPrompts.review("加一个字段", s, 1, List.of(), stat);

        assertThat(first).contains("git diff --stat abc1234..HEAD", "src/A.java", "agent/5335823f", "最多 3 个", "工具只有读")
                .doesNotContain("```diff"); // no patch is pasted in: a large one would be cut silently
        // A re-review starts from the commit that was reviewed last.
        assertThat(CodingPrompts.review("加一个字段", s, 2, List.of(), "def5678", stat))
                .contains("git diff --stat def5678..HEAD");

        // The change is handed over as a file to page through, read-only, and the reviewer may read several parts at once.
        String paged = CodingPrompts.review("加一个字段", s, 1, List.of(), null, stat, Workspace.REVIEW_DIFF, 2158);
        assertThat(paged).contains(Workspace.REVIEW_DIFF, "2158 行", "并行发多个读取", "不要跑 git", "最多 3 个")
                .doesNotContain("```diff");

        // A small change is judged from the diff alone: no source files at all, and a smaller budget with it.
        String small = CodingPrompts.review("加一个字段", s, 1, List.of(), null, stat, Workspace.REVIEW_DIFF, 12);
        assertThat(small).contains("这是小改动").doesNotContain("最多 3 个");
    }

    @Test
    void aReviewCutAtItsBudgetIsAskedForTheConclusionReadingOnlyTheChange() {
        String note = CodingPrompts.concludeNote(Workspace.REVIEW_DIFF);
        assertThat(note).contains(Workspace.REVIEW_DIFF, "用到了工具调用上限", "不要打开其他文件", "不要跑命令", "VERDICT");

        assertThat(CodingPrompts.concludeNote(null)).contains("改动清单和验收标准").doesNotContain(Workspace.REVIEW_DIFF);
    }

    @Test
    void aSecondGoAtTheSameConflictCarriesOnlyWhatIsNew() {
        Workspace.Conflict c = new Workspace.Conflict("1379fdb7 本任务的改动", List.of("a/UsageDtos.java"),
                Map.of("a/UsageDtos.java", "<<<<<<< ours\nx\n"), "main 的新提交", "本任务的提交");

        String first = CodingPrompts.resolve("货币展示", state(), c, null, 1);
        String again = CodingPrompts.resolveAgain(state(), c, "还有冲突标记：a/UsageDtos.java", 2);

        assertThat(again).contains("a/UsageDtos.java", "还有冲突标记");
        assertThat(again.length()).isLessThan(first.length() / 2);
        assertThat(again).doesNotContain("规格：", "冲突片段（", "## 目标");
    }
}
