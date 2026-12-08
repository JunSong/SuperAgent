package com.superagent.plugin.coding;

import com.superagent.plugin.api.HarnessState;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the coding flow says to the agent at each step, and how it reads the answers it needs to check. */
final class CodingPrompts {

    private CodingPrompts() {
    }

    static String spec(String title, String brief, CodingState s, String revision) {
        String base = """
                你在一个编码任务里，当前是【规格】这一步：先读懂代码，再写出这个任务的规格。这一步只读不改，不要编辑任何文件。

                你的工作目录是这个任务专用的 git 工作区（分支 %s，基于 %s 的 %s）。先看仓库根目录的 CLAUDE.md、AGENTS.md、README 等说明，找到相关代码。

                任务：%s
                说明：
                %s

                规格是给人确认、给审查对照用的，写得短而准：整份控制在一屏内（800 字以内），不复述任务说明，不写背景和分析过程。                按下面的格式回复（用这几个二级标题，不要加别的标题）：

                ## 目标
                两三句话：做完后什么变了。

                ## 不做
                只在容易误解范围时写一两条；没有就写「无」。

                ## 验收标准
                1. 3 到 8 条，只写用户会关心的结果（功能行为、页面表现、数据结果），每条一句话，说清怎么判断做到了。                不要把实现细节、代码结构、每个函数和每个测试拆成标准。                合并、推送、开 PR 是审查通过后平台做的交付，不写成标准（任务说明里的「合并到 main」也不写）：                开发不碰这些，审查时也还没发生。
                2. ……

                ## 验证命令
                ```
                每行一条在仓库根目录执行、退出码为 0 才算通过的命令，例如 mvn -o -q test、npm test、node --check path/to/file.js
                ```
                验证命令优先用仓库说明（CLAUDE.md / AGENTS.md）里写的构建和测试命令；没写就按项目类型选（Maven、npm、go test……）。                只跑能证明这次改动的最小范围：先建依赖再跑改动模块的相关测试，例如
                `mvn -q -pl superagent-x -am -DskipTests install` 之后 `mvn -q -pl superagent-x test -Dtest=A,B`；                不要整套全量跑。只写这台机器上能跑的命令，不要写需要网络部署或人工操作的命令。

                ## 实现思路
                要改的文件，每个一行：`文件 — 改什么`（一句话）。

                写好后调用 spec_submit 把整份规格交给平台（平台只认交上来的，不读工作区文件），回复里一句话说明已交即可；                没有这个工具时，就把整份规格直接写在回复里。
                """.formatted(s.branch, s.baseBranch, shortSha(s.baseSha), title, brief == null ? "" : brief);
        return revision == null ? base
                : base + "\n\n用户看了上一版规格后的意见（按它修改，整份重新输出）：\n" + revision;
    }

    /**
     * The retry after an unusable spec asks only for what was missing, not for the whole spec again: a rewrite
     * repeats the first go's reading and output, and usually the same mistake with it.
     */
    static String specRetry(Spec previous) {
        boolean criteria = previous == null || previous.criteria().isEmpty();
        boolean commands = previous == null || previous.commands().isEmpty();
        String missing = criteria && commands ? "「## 验收标准」和「## 验证命令」"
                : criteria ? "「## 验收标准」" : "「## 验证命令」";
        return "上一版还缺可检查的" + missing + "。只输出缺的这几节，不要重复目标、不做和实现思路：\n\n"
                + (criteria ? "## 验收标准\n1. ……（1–3 条，能逐条核对）\n\n" : "")
                + (commands ? "## 验证命令\n```\n每行一条能直接执行的命令，不放解释、说明和提交号\n```\n" : "");
    }

    /**
     * Whether a reply says something beyond "yes"/"go ahead": an approval alone cannot fill in a missing spec, but
     * anything else (even a bare "不") is the person's word and is passed on to the model.
     */
    static boolean contentful(String reply) {
        if (reply == null || bare(reply).isEmpty()) {
            return false;
        }
        if (!approves(reply)) {
            return true;
        }
        String left = bare(reply).replaceAll(YES, " ").replaceAll(YES_FILLER, " ");
        return left.codePoints().filter(c -> !Character.isWhitespace(c)).count() >= 6;
    }

    /** How much of a failing command's output goes back to a model: the end is where it says what broke. */
    static final int LOG_CHARS = 1500;

    /**
     * Keeps the conversation (and so every later turn's cost) from growing. Every tool call is a request that re-reads
     * the whole conversation, so fewer, larger calls cost less than many small ones.
     */
    static final String TOOL_USE = """
            控制上下文和调用次数（每调用一次工具，都要把整段对话重新读一遍，次数越多越贵）：
            - 相关的几条命令放进同一次 Bash，用 `&&` 或 `;` 串起来（比如 `git status && git diff --stat`），不要一条一条分开跑；
            - 找代码先用一次 `grep -rn` 找全要改的地方，再动手，不要边改边找；
            - 同一个文件的几处修改，想清楚后一次改完；整块重写比反复小改更省；
            - 构建和测试用安静模式，只看结尾和失败部分，如 `mvn -q ...`，或加 `| tail -n 80`、`| grep -E "FAIL|ERROR"` 过滤；
            - 读大文件用 grep 或指定行范围，不要整页读；已经读过、也没改过的文件不要重复读；
            - 要等的构建或测试跑一次等它结束，不要用 sleep 再反复 tail 轮询。""";

    /**
     * The opening of a fix conversation, which never saw the develop step: what the task is, what it changed, and the
     * acceptance criteria. The code itself it reads from the workspace, only where the failure points.
     */
    static String fixBrief(String title, CodingState s, String stat) {
        return taskSection(title, null, null) + criteria(s) + """

                开发已经完成并提交在当前工作区；这次改动涉及的文件：
                ```
                %s
                ```
                现在只负责让下面失败的验证通过：先看失败输出定位到具体文件和行，只读需要的部分，不要从头熟悉整个项目。\
                只在这个工作区里改，不要切换分支、不要推送。""".formatted(stat == null || stat.isBlank() ? "（没有读到改动列表）" : stat);
    }

    static String develop(CodingState s) {
        return develop(s, null, null, null, null);
    }

    static String develop(CodingState s, String lastFailure) {
        return develop(s, null, null, null, lastFailure);
    }

    /**
     * {@code lastFailure}: why this step failed last time (null: a first run), so the developer doesn't have to guess.
     * {@code title} / {@code brief} / {@code requirement}: what the task is; a fresh conversation has nothing else.
     */
    static String develop(CodingState s, String title, String brief, String requirement, String lastFailure) {
        String failure = lastFailure == null || lastFailure.isBlank() ? "" : """

                ## 上一次这一步没有跑完
                %s
                （上面的问题多半在平台或环境，不是代码写得不对：先确认它还在不在，再照上面的要求收尾。）
                """.formatted(Git.tail(lastFailure, 1200));
        return taskSection(title, brief, requirement) + """

                规格已经确认。现在是【开发】这一步：在当前工作区按规格实现。
                %s
                - 只在这个工作区里改，不要切换分支、不要动 %s 分支、不要推送。
                - 每完成一块就 git commit（提交信息写清做了什么）；结束时没提交的改动平台会替你提交。
                - 结束前先对照规格的验收标准逐条自查，每条都要做到；做不到就继续改，别带着缺口交付。
                - 自查时只跑和这次改动相关的测试（单个测试类、单个模块），失败就修；全套验证命令交完后平台会自己跑，不用你反复跑全量：
                %s
                - 完成后写简短的交付说明（10 行以内）：改了哪些文件（每个一行：文件 — 改了什么）；\
                有没做到的验收标准就写哪条、为什么；自测跑了什么、结果一句话。不用逐条举证，平台会自己跑验证，审查人会直接看代码。                写好后用 delivery_submit 交给平台；没有这个工具时直接写在回复里。

                %s
                """.formatted(criteria(s), s.baseBranch, commands(s), TOOL_USE) + failure;
    }

    /** The acceptance criteria as a short list, for a conversation that never saw the spec step. */
    private static String criteria(CodingState s) {
        if (s.criteria == null || s.criteria.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n## 验收标准\n");
        for (int i = 0; i < s.criteria.size(); i++) {
            sb.append(i + 1).append(". ").append(s.criteria.get(i).text()).append('\n');
        }
        return sb.toString();
    }

    /**
     * What the task is for, first in every prompt that starts work: the title, the brief, and its requirement as the
     * requirement space holds it now (not as a chat copied it into the brief). Empty for older callers in tests.
     */
    private static String taskSection(String title, String brief, String requirement) {
        if (title == null && brief == null && requirement == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("## 任务\n");
        if (title != null && !title.isBlank()) {
            sb.append(title.strip()).append('\n');
        }
        if (brief != null && !brief.isBlank()) {
            sb.append('\n').append(brief.strip()).append('\n');
        }
        if (requirement != null && !requirement.isBlank()) {
            sb.append("\n## 需求（需求空间里的原文）\n").append(requirement.strip()).append('\n');
        }
        return sb.toString();
    }

    static String fix(CodingState s, CodingState.Round round) {
        StringBuilder failing = new StringBuilder();
        for (CodingState.Check c : round.checks()) {
            if (c.exitCode() != 0) {
                failing.append("\n命令：").append(c.command()).append("\n退出码：").append(c.exitCode())
                        .append("\n输出末尾：\n").append(Git.tail(c.logTail(), LOG_CHARS)).append("\n");
            }
        }
        return """
                平台在工作区里跑了验证命令（第 %d 轮），下面这些没有通过。找到原因并修好代码（不要改验证命令、不要删测试来让它通过），\
                修完只重跑失败的那几个测试或命令（平台随后会再跑全套），然后用一两句话说明改了什么。
                %s
                %s""".formatted(round.round(), failing, TOOL_USE);
    }

    private static final String FOCUS = """
            只找必须修的问题：bug（结果错、会报错、用户能碰到的行为不对）和稳定性风险（崩溃、数据丢失或错乱、并发问题、\
            资源泄漏、安全漏洞、破坏已有功能）。写出来的每一条都会交回开发返工，所以拿不准、影响很小的不要写。
            下面这些都不算问题，不要写：代码风格、命名、注释、可读性、重复调用或小的性能差异（除非真实数据量下会出事）、\
            测试没补全、和规格的写法不一样但结果合理、「可以写得更好」。没有问题就写「无」，不要为了显得仔细而凑问题。""";

    private static final String READ_ONLY = """
            这一步只读：不要编辑、新建或删除文件，不要 git commit；需要时可以读文件、跑不改文件的命令核对。\
            你做的任何改动平台都会撤销。""";

    /**
     * The one look after verification: whether each acceptance criterion is met, and the bugs or stability risks that
     * must be fixed. Another model than the developer's, in a conversation of its own.
     */
    static String review(String title, CodingState s, int round, List<HarnessState.Finding> previous, String stat) {
        return review(title, s, round, previous, null, stat, null, -1);
    }

    static String review(String title, CodingState s, int round, List<HarnessState.Finding> previous, String since,
                         String stat) {
        return review(title, s, round, previous, since, stat, null, -1);
    }

    /**
     * {@code since}: a re-review, given only the change since that commit: it checks the issues that went back and the
     * criteria that weren't met, and whether the fix broke something; what passed before isn't looked at again.
     *
     * <p>The change is not pasted in: the reviewer runs in the task's workspace and reads it there (a large change
     * doesn't fit a prompt, and what doesn't fit would otherwise be silently cut).
     */
    static String review(String title, CodingState s, int round, List<HarnessState.Finding> previous, String since,
                         String stat, String diffFile, int diffLines) {
        StringBuilder carried = new StringBuilder();
        if (!previous.isEmpty()) {
            carried.append("\n## 上一轮交回修复的问题\n开发说已经修了；核对它们是否真的修好。还在的沿用原编号写进问题列表，修好了的不要再写。\n");
            previous.forEach(f -> carried.append("- ").append(ReviewLoop.tag(f.id())).append(" ").append(f.text())
                    .append(f.where() == null ? "" : " | " + f.where()).append("\n"));
        }
        if (!s.pendingRebuttals.isEmpty()) {
            carried.append("\n## 开发不同意的问题\n开发对下面这些问题提出了反对意见。逐条裁定：理由成立写「接受」（这个问题以后不再算），不成立写「驳回」并说明为什么。\n");
            s.pendingRebuttals.forEach(r -> carried.append("- ").append(ReviewLoop.tag(r.id())).append("：").append(r.reason()).append("\n"));
        }
        StringBuilder criteria = new StringBuilder();
        for (int i = 0; i < s.criteria.size(); i++) {
            if (since == null || !s.criteria.get(i).met()) {
                criteria.append(i + 1).append(". ").append(s.criteria.get(i).text()).append("\n");
            }
        }
        if (criteria.isEmpty()) {
            criteria.append("（上一轮都满足了，这一轮不用再判，「验收标准」一节写「无」）\n");
        }
        CodingState.Round last = s.rounds.isEmpty() ? null : s.rounds.get(s.rounds.size() - 1);
        String scope = since == null
                ? "你要判断两件事：验收标准有没有做到，有没有必须修的问题。"
                : "这是复审：上一轮已经审过全部改动，这一轮只看三件事：上一轮交回的问题修好没有、下面列出的验收标准做到没有、"
                + "修复带来的新改动有没有引出必须修的问题。上一轮已经通过的部分不要再审。";
        String diffLabel = since == null ? "这次改动（从提交 " + shortSha(s.baseSha) + " 起）"
                : "上一轮审查之后的改动（从提交 " + shortSha(since) + " 起）";
        String from = shortSha(since == null ? s.baseSha : since);
        // The whole change is handed over as a file to page through (pasting it into the prompt gets cut when large,
        // and reading the files one by one takes dozens of slow round trips). The reviewer reads, never runs anything.
        boolean small = diffLines >= 0 && diffLines <= CodingHarness.SMALL_REVIEW_LINES;
        String howToRead = diffFile == null
                ? "改动清单在上面：打开这些文件，读改动前后的代码（工具只有读，不要跑命令）。"
                : "完整改动已经写在工作区的 " + diffFile + "（" + diffLines + " 行）。先把整个文件读完"
                        + "（一次并行发 2–3 段读取，每段 400–600 行），它本身就是这次要审的全部内容。"
                        + "不要跑 git、构建或测试：这一步只看代码。";
        return """
                你是这个编码任务的审查人（第 %d 轮）。代码是另一个模型写的，过程你没有参与；平台已经跑过验证命令。\
                %s
                %s
                工作目录里就是改完的代码（分支 %s）。

                这次改动的文件（git diff --stat %s..HEAD）：
                %s

                看改动时：
                1. %s
                2. 一次并行发多个读取（多个文件、多段一起读），不要一条一条来。
                3. %s
                只看这段改动（从提交 %s 起），之前的代码不算这一次的。够了就下结论。

                %s

                任务：%s

                验收标准：
                %s
                开发的交付说明：
                %s

                验证结果（平台自己跑的）：%s

                %s：
                %s
                回复要短，只写结论，不复述任务和代码。按下面的格式：

                ## 验收标准
                每条一行，编号和上面一致：`N. ✅` 或 `N. ❌ | 哪里没做到`。只有代码或行为确实没做到才写 ❌；\
                交付说明没写、但代码里做到了的算 ✅。合并、推送、开 PR 这类标准一律算 ✅：那是审查通过后平台做的。

                ## 问题
                每个问题一行：`- [严重] #编号 描述 | 文件:行号`，描述一两句话，说清会出什么事。上一轮的问题还在就沿用它的编号，新问题不写编号。\
                最多 5 条，按严重程度排。没有就写「无」。

                ## 裁定
                （有「开发不同意的问题」时）每条一行：`裁定 #编号：接受 | 理由` 或 `裁定 #编号：驳回 | 理由`

                ## 结论
                最后单独一行：标准全部 ✅ 且没有问题写 `VERDICT: PASS`，否则写 `VERDICT: FAIL`。
                """.formatted(round, scope, READ_ONLY, s.branch, from, blankAs(stat), howToRead,
                small ? "这是小改动（" + diffLines + " 行）：只看上面的 diff 文件，不需要打开源文件。"
                        : "diff 已经说明改动，足够下结论。只有确实看不出上下文时，才打开 diff 里列出的文件，"
                                + "最多 2 个，只看改动附近 60 行左右，不要通读整个文件、不要翻仓库的其他地方；"
                                + "打开过的文件不要重复读。",
                from, FOCUS, title, criteria,
                blankAs(s.handoff),
                last == null ? "（没有）" : (last.passed() ? "第 " + last.round() + " 轮全部通过" : "第 " + last.round() + " 轮有失败"),
                diffLabel, carried);
    }

    static String fixReview(List<HarnessState.Finding> findings, String from, String feedback) {
        StringBuilder sb = new StringBuilder(from).append("发现了下面这些问题，请在当前工作区里修好，修完自己跑一遍验证命令：\n");
        for (HarnessState.Finding f : findings) {
            sb.append("- ").append(ReviewLoop.tag(f.id())).append(" ").append(f.text());
            if (f.where() != null && !f.where().isBlank()) {
                sb.append("（").append(f.where()).append("）");
            }
            sb.append("\n");
        }
        if (feedback != null) {
            sb.append("\n用户的修改意见（优先照这个改）：\n").append(feedback).append("\n");
        }
        return sb.append("""

                只修这些问题，不要顺手重构或优化别的地方。认为某条不是问题、不该改的，可以不改，但要说明理由，审查人会裁定。最后按编号逐条回复，每条一行：
                `问题 #编号：已修 | 改了什么` 或 `问题 #编号：不同意 | 理由`
                （验收标准的编号写成 `问题 验收 N`）

                """ + TOOL_USE).toString();
    }

    /** The marker a resolver writes when the two sides want contradictory things: the user decides, not the model. */
    static final String INTENT_CLASH = "CONFLICT: INTENT";

    static String resolve(String title, CodingState s, Workspace.Conflict c, String feedback, int round) {
        StringBuilder hunks = new StringBuilder();
        c.hunks().forEach((f, h) -> hunks.append("\n### ").append(f).append("\n```\n").append(h).append("```\n"));
        return """
                现在是【解决冲突】这一步（第 %d 轮）。任务做完了，要合并回 %s；这期间 %s 上有了新的提交，平台把你的分支变基上去时，\
                提交「%s」和它们碰到了同一处，变基停在这里。

                在当前工作区里把下面这些文件的冲突解决掉：%s

                要求：
                - 先读懂两边各自想做什么（下面有双方的提交说明，需要时用 git show / git log 看具体改动），在保留双方功能的前提下合并。\
                不能简单地整块选「ours」或「theirs」把一方覆盖掉。
                - 解决后文件里不能再有 <<<<<<<、=======、>>>>>>> 冲突标记。
                - 只改冲突相关的地方；不要执行 git rebase --continue / --abort / --skip，不要 git commit、不要切分支，这些由平台来做。
                - 可以跑验证命令确认没改坏：
                %s
                - 如果两边的意图本身互相矛盾（比如同一个字段被改成两种不同的含义），不要硬合：单独一行写 `%s`，\
                然后说明是哪两处改动冲突、各自想达到什么、你推荐怎么处理，等用户决定。
                - 完成后用几句话说明每个文件是怎么合的。

                任务：%s

                %s 这边新增的提交：
                %s

                本任务的提交：
                %s

                冲突片段（<<<<<<< 到 ======= 是 %s 这边，======= 到 >>>>>>> 是本任务这边）：
                %s
                规格：
                %s
                """.formatted(round, s.baseBranch, s.baseBranch, c.commit(), String.join("、", c.files()), commands(s),
                INTENT_CLASH, title, s.baseBranch, blankAs(c.baseLog()), blankAs(c.taskLog()), s.baseBranch, hunks,
                s.spec == null ? "（没有）" : s.spec)
                + guidance(s, feedback);
    }

    /**
     * A later go at the same conflict in the same conversation: the spec, the conflicted parts and both sides' commits
     * are already in it, so this carries only what is new (the files and why the last go didn't pass).
     */
    static String resolveAgain(CodingState s, Workspace.Conflict c, String feedback, int round) {
        return """
                还是【解决冲突】这一步（第 %d 轮），同一个提交「%s」，文件：%s。
                上一轮没有通过：%s
                冲突片段还在这些文件里（可以用 git diff 看）。在上面的基础上继续处理，处理完用几句话说明每个文件是怎么合的。
                """.formatted(round, c.commit(), String.join("、", c.files()), feedback == null ? "（没给原因）" : feedback)
                + (s.conflictHint == null ? "" : "\n用户对解决冲突的指示（优先照这个做）：\n" + s.conflictHint + "\n");
    }

    /** A small change: no separate spec step, so the plan (what it touches, the criteria, the commands) opens the answer. */
    static String developSmall(CodingState s, String lastFailure) {
        return developSmall(s, null, null, null, lastFailure);
    }

    /** A small change, told what the task is: without this it has only the steps and nothing to do. */
    static String developSmall(CodingState s, String title, String brief, String requirement, String lastFailure) {
        String failure = lastFailure == null || lastFailure.isBlank() ? ""
                : "\n\n## 上一次这一步没有跑完\n" + Git.tail(lastFailure, 1200)
                        + "\n（上面的问题多半在平台或环境，不是代码写得不对：先确认它还在不在，再照下面的要求收尾。）\n";
        return taskSection(title, brief, requirement) + """

                这是一个小改：改动落在 1–2 个文件里，不碰公共接口、数据结构、迁移和并发。平台跳过了单独的规格一步，\
                所以开始改之前，先在回复里写清下面三节（平台按它们做验证和验收）：

                ## 改动点
                - 文件路径 — 改什么（一行一处）

                ## 验收标准
                1. ……（1–3 条，能逐条核对）

                ## 验证命令
                用代码块包住命令，每行一条，尽量只跑相关的测试，例如 mvn -q -pl superagent-cost test -Dtest=XxxTest

                写完三节再在当前工作区里改，不要切分支、不要推送；每完成一块就 git commit，结束时没提交的改动平台会替你提交。\
                最后用几句话说明改了什么、验证结果。
                """ + failure;
    }

    /** The small change's plan was missing a part the platform can check on. */
    static String planRetry() {
        return "回复里缺少「改动点」「验收标准」或「验证命令」其中一节，平台没法检查。补上这三节（不用重写实现说明），然后继续。";
    }

    /** After the rebase went through, the checks found something: fix it in the worktree (no rebase under way now). */
    static String resolveFix(CodingState s, String feedback, int round) {
        return """
                【解决冲突】第 %d 轮：变基已经完成，但平台检查解决结果时没有通过。请在当前工作区里修好\
                （不要改验证命令、不要删测试），修完自己跑一遍验证命令，然后用几句话说明改了什么。
                如果发现两边的意图本身互相矛盾，单独一行写 `%s`，说明是哪两处冲突、推荐怎么处理。
                """.formatted(round, INTENT_CLASH) + guidance(s, feedback);
    }

    private static String guidance(CodingState s, String feedback) {
        StringBuilder sb = new StringBuilder();
        if (feedback != null) {
            sb.append("\n上一轮没有通过的原因（这一轮要解决）：\n").append(feedback).append("\n");
        }
        if (s.conflictHint != null) {
            sb.append("\n用户对解决冲突的指示（优先照这个做）：\n").append(s.conflictHint).append("\n");
        }
        return sb.toString();
    }

    static String resolveReview(String title, CodingState s, List<String> files, String snippets, String diff) {
        return """
                你是独立审查人，只看这次【解决冲突】做得对不对。背景：编码任务「%s」要合并回 %s，变基时和 %s 上新提交的改动碰到了同一处，\
                另一个模型解决了冲突。工作目录里就是解决后的代码。
                %s
                只回答一件事：冲突文件（%s）里，%s 那边和本任务这边的功能是不是都保留了，有没有一方被整块覆盖、有没有合坏（逻辑错、重复、漏掉）。\
                不评价写法，不审查和冲突无关的代码，不要过度审查；只报严重或一般（会出 bug）的问题。

                冲突时的片段（<<<<<<< 到 ======= 是 %s 这边，======= 到 >>>>>>> 是本任务这边）：
                %s
                解决后，本任务在这些文件上相对 %s 最新提交的改动：
                ```diff
                %s
                ```

                按下面的格式回复：

                ## 问题
                每个问题一行：`- [严重] 描述 | 文件:行号`。没有就写「无」。

                ## 结论
                最后单独一行：没有严重和一般问题写 `VERDICT: PASS`，否则写 `VERDICT: FAIL`。
                """.formatted(title, s.baseBranch, s.baseBranch, READ_ONLY, String.join("、", files), s.baseBranch,
                s.baseBranch, snippets.isBlank() ? "（没有留下）\n" : snippets, s.baseBranch, diff);
    }

    /** Whether the resolver stopped because the two sides contradict each other. */
    static boolean intentClash(String text) {
        return text != null && text.lines().anyMatch(l -> l.strip().replaceAll("[`*]", "").equalsIgnoreCase(INTENT_CLASH));
    }

    private static String blankAs(String s) {
        return s == null || s.isBlank() ? "（没有）" : s;
    }

    // --- reading the answers ---

    /** A placeholder instead of a plan ("待明确要做什么", "TBD"): the sections exist but name no work, which is worse than none. */
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "待确定|待明确|待定位|待补充|请补充|无法确定|不清楚|TBD|TODO", Pattern.CASE_INSENSITIVE);

    record Spec(String text, List<String> criteria, List<String> commands) {
        boolean usable() {
            return !criteria.isEmpty() && !commands.isEmpty()
                    && criteria.stream().noneMatch(Spec::placeholder) && commands.stream().noneMatch(Spec::placeholder);
        }

        private static boolean placeholder(String line) {
            return PLACEHOLDER.matcher(line).find();
        }
    }

    static Spec parseSpec(String text) {
        String t = text == null ? "" : text.strip();
        List<String> criteria = new ArrayList<>();
        for (String line : section(t, "验收标准").lines().toList()) {
            Matcher m = Pattern.compile("^(\\s*)(?:\\d+[.、)）]|[-*])\\s*(.+)$").matcher(line);
            if (m.find() && !m.group(2).isBlank()) {
                if (!m.group(1).isEmpty() && line.stripLeading().matches("[-*]\\s.*") && !criteria.isEmpty()) {
                    criteria.set(criteria.size() - 1, criteria.get(criteria.size() - 1) + " " + m.group(2).strip()); // a sub-point
                } else {
                    criteria.add(m.group(2).strip());
                }
            }
        }
        List<String> commands = new ArrayList<>();
        String cmds = section(t, "验证命令");
        Matcher block = Pattern.compile("```[\\w-]*\\n(.*?)```", Pattern.DOTALL).matcher(cmds);
        boolean fenced = block.find();
        String body = fenced ? block.group(1) : cmds.strip();
        for (String line : body.lines().toList()) {
            if (line.isBlank()) continue;
            String c = line.strip().replaceFirst("^[-*]\\s+", "").replaceFirst("^\\$\\s+", "");
            if (!c.isEmpty() && !c.startsWith("#") && !c.startsWith("每行")) {
                commands.add(command(c));
            }
        }
        commands.removeIf(String::isEmpty);
        return new Spec(t, criteria, commands);
    }

    /**
     * A command as written, without the prose an agent sometimes appends to it. A line that is prose comes back
     * empty: run in a shell it fails with a quote error or 127, and every fix round then "fails" with nothing wrong
     * in the code.
     */
    static String command(String line) {
        String c = line.strip().replaceAll("^`|`$", "");
        boolean cut = false;
        int cjk = firstCjk(c);
        if (cjk >= 0) { // the explanation starts here: everything from it is the agent's own words
            c = c.substring(0, cjk).strip().replaceAll("[`\\\\]+$", "").strip();
            cut = true;
        }
        if (c.isEmpty() || !EXECUTABLE.matcher(c.split("\\s+", 2)[0]).matches()) {
            return "";
        }
        if (cut && !balanced(c)) {
            return ""; // a command the prose cut in half: left out rather than run broken
        }
        return c;
    }

    private static final Pattern EXECUTABLE = Pattern.compile("[A-Za-z0-9_./~$][A-Za-z0-9_./~$=:+-]*");

    /** Stored commands read through {@link #command}: prose dropped, empties and repeats gone (an old task heals). */
    static List<String> commands(List<String> stored) {
        return stored == null ? List.of() : stored.stream().map(CodingPrompts::command).filter(c -> !c.isEmpty()).distinct().toList();
    }

    /** A check the shell could not start at all (syntax error, not runnable, not found), rather than one that failed. */
    static boolean commandNotRun(int exitCode) {
        return exitCode == 2 || exitCode == 126 || exitCode == 127;
    }

    /**
     * Where the explanation starts — the first Chinese or Japanese character, or a full-width mark ("（", "，") — or -1.
     * A shell command is ASCII (paths may hold anything, but a command line with "（" in it has prose in it).
     */
    private static int firstCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            int cp = s.codePointAt(i);
            if (cp >= 0x2E80) { // CJK radicals on: characters, kana, hangul, full-width punctuation
                return i;
            }
        }
        return -1;
    }

    /** Quotes paired, so a command cut by an explanation isn't run with its string left open. */
    private static boolean balanced(String c) {
        return c.chars().filter(ch -> ch == '\'').count() % 2 == 0
                && c.chars().filter(ch -> ch == '"').count() % 2 == 0;
    }

    record Ruling(String id, boolean accepted, String reason) {
    }

    /** {@code verdict}: PASS | FAIL, FAIL when the answer has no VERDICT line. */
    record Review(List<HarnessState.Finding> findings, List<Ruling> rulings, String verdict) {
    }

    private static final Pattern FINDING = Pattern.compile(
            "(?m)^\\s*[-*]?\\s*\\[(严重|一般|建议)]\\s*(?:#(\\w+)\\s*)?(.+?)\\s*(?:\\|\\s*(.+?))?\\s*$");
    private static final Pattern RULING = Pattern.compile("(?m)裁定\\s*(?:#|验收\\s*)?(\\w+)\\s*[：:]\\s*(接受|驳回)\\s*(?:\\|\\s*(.+?))?\\s*$");
    private static final Pattern VERDICT = Pattern.compile("(?mi)^[\\s>*`_-]*VERDICT\\s*[：:]\\s*[*`_]*\\s*(PASS|FAIL)\\b");
    private static final Pattern REBUTTAL = Pattern.compile("(?m)问题\\s*(#|验收\\s*)?(\\w+)\\s*[：:]\\s*不同意\\s*(?:\\|\\s*(.+?))?\\s*$");
    private static final Pattern CHECKED = Pattern.compile("(?m)^\\s*(?:验收\\s*)?(\\d+)\\s*[.、:：)）]?\\s*(✅|❌)[ \\t]*(?:[|｜][ \\t]*)?(.*?)[ \\t]*$"); // within the line: a bare ✅ must not swallow the next

    static Review parseReview(String text) {
        String t = text == null ? "" : text;
        List<HarnessState.Finding> findings = new ArrayList<>();
        Matcher m = FINDING.matcher(t);
        while (m.find()) {
            findings.add(new HarnessState.Finding(severity(m.group(1)), m.group(3).strip(),
                    m.group(4) == null ? null : m.group(4).strip(), "open", m.group(2)));
        }
        List<Ruling> rulings = new ArrayList<>();
        Matcher r = RULING.matcher(t);
        while (r.find()) {
            String id = r.group(0).matches("(?s)裁定\\s*验收.*") ? "AC" + r.group(1) : r.group(1);
            rulings.add(new Ruling(id, r.group(2).equals("接受"), r.group(3) == null ? null : r.group(3).strip()));
        }
        return new Review(findings, rulings, verdict(t));
    }

    /** Whether the answer had a VERDICT line at all (an answer cut short has none). */
    static boolean hasVerdict(String text) {
        return VERDICT.matcher(text == null ? "" : text).find();
    }

    /** Asked again when the last answer had neither a verdict nor findings: answer in the format, nothing else. */
    static String retryNote() {
        return "\n\n（上一轮的回复里没有 `VERDICT` 行，也没有问题列表，平台没法判断。这次只按格式回答：验收标准逐条、"
                + "问题列表、最后一行的 `VERDICT: PASS` 或 `VERDICT: FAIL`。）";
    }

    /**
     * Asked again when the review ran to its tool-call budget without a conclusion: read only the diff (it is the
     * change), then answer; no source files, no commands.
     */
    static String concludeNote(String diffFile) {
        String what = diffFile == null ? "改动清单和验收标准" : "diff 文件 " + diffFile + "（可分段并行读）";
        return "\n\n（上一轮用到了工具调用上限，没有给出结论。这次只读" + what + "，不要打开其他文件、不要跑命令，"
                + "读完直接按上面的格式给出结论，最后一行写 `VERDICT: PASS` 或 `VERDICT: FAIL`；没看到的不猜。）";
    }

    /** The last VERDICT line's word; FAIL without one. */
    static String verdict(String text) {
        Matcher v = VERDICT.matcher(text == null ? "" : text);
        String out = "FAIL";
        while (v.find()) {
            out = v.group(1).toUpperCase(Locale.ROOT);
        }
        return out;
    }

    /** Each criterion as the review checked it; one the answer skipped counts as met (a review lists what's wrong). */
    static List<HarnessState.Criterion> parseCriteria(String text, List<HarnessState.Criterion> criteria) {
        List<HarnessState.Criterion> checked = new ArrayList<>();
        criteria.forEach(c -> checked.add(new HarnessState.Criterion(c.text(), true, null)));
        Matcher c = CHECKED.matcher(section(text == null ? "" : text, "验收标准"));
        while (c.find()) {
            int i = Integer.parseInt(c.group(1)) - 1;
            if (i >= 0 && i < checked.size()) {
                String why = c.group(3).replaceFirst("^[|｜]\\s*", "").strip();
                checked.set(i, new HarnessState.Criterion(checked.get(i).text(), c.group(2).equals("✅"), why.isEmpty() ? null : why));
            }
        }
        return checked;
    }

    /** Where the developer disagreed, by issue id (criterion N as {@code ACN}). */
    static List<HarnessState.Rebuttal> parseRebuttals(String text) {
        List<HarnessState.Rebuttal> out = new ArrayList<>();
        Matcher m = REBUTTAL.matcher(text == null ? "" : text);
        while (m.find()) {
            String id = m.group(1) != null && m.group(1).startsWith("验收") ? "AC" + m.group(2) : m.group(2);
            out.add(new HarnessState.Rebuttal(id, m.group(3) == null ? "（没有写理由）" : m.group(3).strip(), null, null));
        }
        return out;
    }

    /** "确认" and its kin, or the confirm button's text, as an approval; anything else is feedback. */
    static boolean approves(String reply) {
        String r = bare(reply);
        return !asks(reply) && r.matches(".*" + YES + ".*") && r.matches("(" + YES + "|" + YES_FILLER + ")+");
    }

    /** Says yes on its own. */
    private static final String YES = "(确认|继续|同意|可以|没问题|开始|好的|好|行|okay|ok|approved|approve|yes|lgtm|confirmed|confirm|goahead)";
    /** May stand next to a yes without changing it (the page's confirm button included), never on its own. */
    private static final String YES_FILLER = "(第[一二三四五六七八九十0-9]+个|这个任务|任务|两个|都|全部|规格|开发|交付|合并|执行|按|照|你的|您的|这个|方案|建议|就|这样|来|做|吧|了|的|请|我|asyouproposed|please)";

    /** A reply at delivery or at a conflict that says to hold on, or asks something: nothing goes on because of it. */
    static boolean holds(String reply) {
        String r = reply.strip().toLowerCase(Locale.ROOT);
        return r.matches("(?s)^(不|别|勿|先|等|停|暂|取消|no\\b|not\\b|don'?t|stop|wait|hold|cancel).*")
                || r.matches("(?s).*(不要|先别|先不|暂不|别|勿)(再|用|急着)?(合并|交付|继续|推送|提交|开始|解决|动).*")
                || asks(r) || r.matches("(?s).*(为什么|怎么回事|why\\b).*");
    }

    /** A reply at delivery that says to deliver, in so many words or with an instruction how. */
    static boolean goesOn(String reply) {
        return !holds(reply) && (approves(reply) || reply.matches("(?s).*(继续|合并|交付|推送|解决|为准|保留|覆盖|重试|再试|确认|同意).*"));
    }

    private static boolean asks(String reply) {
        return reply != null && reply.strip().matches("(?s).*([?？]|吗|呢)\\s*[。.]?$");
    }

    private static String bare(String reply) {
        return reply == null ? "" : reply.strip().toLowerCase(Locale.ROOT).replaceAll("[\\p{Punct}\\s。，、！？；：…]", "");
    }

    /**
     * A reply that only says "go on" ("继续", "确认", "好的，继续"), with nothing else in it; "继续，以 main 为准" is not:
     * the rest of it is an instruction.
     */
    static boolean bareApproval(String reply) {
        if (reply == null) {
            return false;
        }
        String r = bare(reply);
        return r.matches("(确认|继续|同意|可以|没问题|开始|好的|好|ok|okay|approve|yes|lgtm|交付|合并|重试|再试|吧|了)+");
    }

    /**
     * The delivery stop, as a turn in the developer's own conversation: it answers the user in its own words, then
     * names the action in one line. The platform performs the merge; this only decides what to do and where.
     */
    static String deliveryChat(String base, String branch, String branches, String pending, String reply) {
        return """
                你在一个编码任务的【交付】这一步：工作已经做完，停在这里等用户拍板。
                你的工作分支是 %s，任务开始时在 %s。本地已有分支：%s。

                上次停在这里时，任务问的是：
                %s

                用户刚回复：
                %s

                先用一两句自然的话回复用户，说明你理解他要什么。如果他让你先改代码，就先照做，改完再回复。
                最后另起一行，只写下一步要做的事：
                - 要合并/交付：ACTION: MERGE <分支>（只能从上面的本地分支里选；用户点名了哪个分支就用他的，
                  不要用默认值覆盖；他没点名才用 %s）
                - 先不合并、只是提问或要先改：ACTION: HOLD

                不要 push，也不要自己合并：平台会照这一行执行。
                """.formatted(branch, base, branches,
                pending == null || pending.isBlank() ? "（没有）" : pending, reply, base);
    }

    /** Where the developer said to deliver ("MERGE <branch>"), or "HOLD"; null when it wrote no action line. */
    static String actionOf(String text) {
        if (text == null) {
            return null;
        }
        Matcher m = ACTION.matcher(text);
        String last = null;
        while (m.find()) {
            last = m.group(1).strip();
        }
        return last;
    }

    /** The developer's reply without the ACTION line: what the user reads. */
    static String withoutAction(String text) {
        return text == null ? "" : ACTION.matcher(text).replaceAll("").strip();
    }

    /** Last line only, so an example or a quote earlier in the reply can't be taken for the decision. */
    private static final Pattern ACTION = Pattern.compile("(?m)^\\s*ACTION:\\s*(MERGE(?:\\s+[^\\s`]+)?|HOLD)\\s*$");

    /**
     * A terse, unambiguous confirmation ("继续", "确认", "直接合并到 dev-9"): the platform can act without spending a
     * model turn. Anything with a question, a negation, or extra instruction returns null and goes to the session.
     */
    static String quickDelivery(String reply) {
        if (reply == null) {
            return null;
        }
        String r = reply.strip().replaceAll("[。！!]+$", "").strip();
        if (r.isEmpty() || r.contains("?") || r.contains("？") || r.contains("吗") || r.contains("呢")
                || r.matches(".*(不|别|勿|先等|等一下|暂时).*")) {
            return null;
        }
        Matcher merge = Pattern.compile("^(?:直接)?(?:合并|合入)(?:到|进)?\\s*([^\\s，,。]+)?$").matcher(r);
        if (merge.matches()) {
            return "MERGE" + (merge.group(1) == null || merge.group(1).isBlank() ? "" : " " + merge.group(1).strip());
        }
        Matcher yesMerge = Pattern.compile(
                "^(?:继续|确认|好的?|可以|行)[，, ]*(?:直接)?(?:合并|合入)(?:到|进)?\\s*([^\\s，,。]+)?$").matcher(r);
        if (yesMerge.matches()) {
            return "MERGE" + (yesMerge.group(1) == null || yesMerge.group(1).isBlank() ? "" : " " + yesMerge.group(1).strip());
        }
        if (r.matches("(继续|确认|好的?|可以|行|ok|okay|交付)([，, ]*(继续|确认|合并|交付))?")) {
            return "MERGE";
        }
        return null;
    }

    /** The short turn after the develop tool budget ran out: write now, stop exploring. */
    static String developConclude() {
        return """
                工具调用预算到了，先停一下：不要再读文件、不要再搜索。
                直接按已经确认的规格把改动写出来，能写多少写多少；写完用几句话说明改了哪些文件、哪些还没做。
                如果确实因为缺信息写不了，直接说清楚缺什么，不要继续读代码。
                """;
    }

    static String section(String text, String heading) {
        Matcher m = Pattern.compile("(?ms)^#{1,3}\\s*" + heading + "\\s*$(.*?)(?=^#{1,3}\\s|\\z)").matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String commands(CodingState s) {
        StringBuilder sb = new StringBuilder();
        s.verifyCommands.forEach(c -> sb.append("  ").append(c).append("\n"));
        return sb.toString().stripTrailing();
    }

    static String severity(String label) {
        return switch (label) {
            case "严重" -> "high";
            case "一般" -> "medium";
            default -> "low";
        };
    }

    static String label(String severity) {
        return switch (severity) {
            case "high" -> "严重";
            case "medium" -> "一般";
            default -> "建议";
        };
    }

    static String shortSha(String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(7, sha.length()));
    }
}
