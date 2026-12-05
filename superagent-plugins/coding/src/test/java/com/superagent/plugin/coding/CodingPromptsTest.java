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
    void aPlanThatOnlySaysItIsStillToBeDecidedIsNoPlan() {
        String placeholder = """
                ## 改动点
                - 待确定：消息中没有提供本次小改的功能描述或目标文件。

                ## 验收标准
                1. 待明确要修改的行为后确定。

                ## 验证命令
                待定位目标文件和相关测试后确定。
                """;
        assertThat(CodingPrompts.parseSpec(placeholder).usable()).isFalse();

        String real = """
                ## 改动点
                - A.java — 加字段

                ## 验收标准
                1. 字段在

                ## 验证命令
                mvn -q test
                """;
        assertThat(CodingPrompts.parseSpec(real).usable()).isTrue();
    }

    @Test
    void aRetryAsksOnlyForTheSectionsTheSpecWasMissing() {
        String both = CodingPrompts.specRetry(null);
        assertThat(both).contains("验收标准", "验证命令", "只输出缺的这几节");

        CodingPrompts.Spec onlyCommands = CodingPrompts.parseSpec("""
                ## 目标
                做点事。
                ## 验收标准
                1. 事情做了
                ## 验证命令
                """);
        assertThat(CodingPrompts.specRetry(onlyCommands)).doesNotContain("1. ……").contains("验证命令");
    }

    @Test
    void aBareApprovalIsNoRevision() {
        assertThat(CodingPrompts.contentful("确认")).isFalse();
        assertThat(CodingPrompts.contentful("继续")).isFalse();
        assertThat(CodingPrompts.contentful("Confirmed. Go ahead as you proposed.")).isFalse();
        assertThat(CodingPrompts.contentful("验收标准：命令能跑通；验证命令用 mvn -q test")).isTrue();
    }

    @Test
    void aCommandLineKeepsTheCommandAndDropsTheExplanation() {
        assertThat(CodingPrompts.command("mvn -q test")).isEqualTo("mvn -q test");
        assertThat(CodingPrompts.command("`mvn -q test`")).isEqualTo("mvn -q test");
        // The agent's own words after the command are not part of it (task #110: they ran and always failed).
        assertThat(CodingPrompts.command("mvn -q test -DargLine=\"-Djava.io.tmpdir=$TMPDIR\"`（只影响临时目录）"))
                .isEqualTo("mvn -q test -DargLine=\"-Djava.io.tmpdir=$TMPDIR\"");
        assertThat(CodingPrompts.command("实现已提交在本地 `f9950948`，测试全部通过。")).isEmpty();
        // A command the explanation cut in half (an open quote) is left out rather than run broken.
        assertThat(CodingPrompts.command("mvn test -Dx=\"abc（说明）")).isEmpty();
        assertThat(CodingPrompts.commandNotRun(2)).isTrue();   // a shell that couldn't parse it
        assertThat(CodingPrompts.commandNotRun(127)).isTrue(); // a name it doesn't know
        assertThat(CodingPrompts.commandNotRun(1)).isFalse();  // a test that ran and failed
        // Commands an older task stored with its plan's prose run clean now (task #110).
        assertThat(CodingPrompts.commands(List.of("test -f t.txt", "test -f t.txt`（说明）", "实现已提交，全部通过。", "test -f t.txt")))
                .containsExactly("test -f t.txt");
    }

    @Test
    void verificationCommandsDoNotAbsorbExplanationsOrDeliveryText() {
        String malformed = """
                ## 验收标准
                1. 测试通过
                ## 验证命令
                mvn -q test`（临时目录的说明）

                实现已提交在本地 `f9950948`，测试通过。
                """;
        assertThat(CodingPrompts.parseSpec(malformed).commands()).containsExactly("mvn -q test");

        String fenced = """
                ## 验收标准
                1. 测试通过
                ## 验证命令
                ```sh
                mvn -q test
                ```
                实现已提交在本地 `f9950948`，测试通过。
                """;
        assertThat(CodingPrompts.parseSpec(fenced).commands()).containsExactly("mvn -q test");
    }

    @Test
    void verificationCommandsAcceptInlineCodeAndBlankSeparatedCommands() {
        String spec = """
                ## 验收标准
                1. 测试通过
                ## 验证命令
                `mvn -q test`

                - `mvn -q -pl superagent-plugins/coding test`

                mvn -q verify
                """;
        assertThat(CodingPrompts.parseSpec(spec).commands()).containsExactly(
                "mvn -q test", "mvn -q -pl superagent-plugins/coding test", "mvn -q verify");
    }

    @Test
    void aSmallChangesTurnCarriesWhatTheTaskIsAndItsRequirement() {
        CodingState s = state();
        s.small = true;
        String prompt = CodingPrompts.developSmall(s, "McpClient 支持 tools/call", "给 McpClient 加 callTool",
                "让平台能调用 MCP 工具\n\n在 McpClient 上加 callTool。", null);
        assertThat(prompt).contains("## 任务", "McpClient 支持 tools/call", "给 McpClient 加 callTool",
                "## 需求（需求空间里的原文）", "在 McpClient 上加 callTool");
    }

    @Test
    void theReviewerFindsTheChangeInTheWorkspaceInsteadOfBeingHandedTheDiff() {
        CodingState s = state();
        s.baseSha = "abc1234";
        s.branch = "agent/5335823f";

        String stat = " src/A.java | 10 +++++-----\n 1 file changed, 5 insertions(+), 5 deletions(-)";
        String first = CodingPrompts.review("加一个字段", s, 1, List.of(), stat);

        assertThat(first).contains("git diff --stat abc1234..HEAD", "src/A.java", "agent/5335823f", "最多 2 个", "工具只有读")
                .doesNotContain("```diff"); // no patch is pasted in: a large one would be cut silently
        // A re-review starts from the commit that was reviewed last.
        assertThat(CodingPrompts.review("加一个字段", s, 2, List.of(), "def5678", stat))
                .contains("git diff --stat def5678..HEAD");

        // The change is handed over as a file to page through, read-only, and the reviewer may read several parts at once.
        String paged = CodingPrompts.review("加一个字段", s, 1, List.of(), null, stat, Workspace.REVIEW_DIFF, 2158);
        assertThat(paged).contains(Workspace.REVIEW_DIFF, "2158 行", "并行发 2–3 段读取", "不要跑 git", "最多 2 个")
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
    void aTerseConfirmationIsActedOnWithoutAModelTurn() {
        assertThat(CodingPrompts.quickDelivery("继续")).isEqualTo("MERGE");
        assertThat(CodingPrompts.quickDelivery("确认")).isEqualTo("MERGE");
        assertThat(CodingPrompts.quickDelivery("好的，继续")).isEqualTo("MERGE");
        assertThat(CodingPrompts.quickDelivery("直接合并到 dev-9")).isEqualTo("MERGE dev-9");
        assertThat(CodingPrompts.quickDelivery("合并到dev-9")).isEqualTo("MERGE dev-9");
        assertThat(CodingPrompts.quickDelivery("继续，合并到 dev-9")).isEqualTo("MERGE dev-9");

        // A question, a negation or an extra instruction is not a terse yes: the developer answers it.
        assertThat(CodingPrompts.quickDelivery("可以合并到 dev-9 吗？")).isNull();
        assertThat(CodingPrompts.quickDelivery("先不要合并")).isNull();
        assertThat(CodingPrompts.quickDelivery("继续，以 main 为准")).isNull();
        assertThat(CodingPrompts.quickDelivery("直接合并到dev-9？")).isNull();
    }
}
