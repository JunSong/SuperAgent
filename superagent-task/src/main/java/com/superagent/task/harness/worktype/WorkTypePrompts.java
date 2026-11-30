package com.superagent.task.harness.worktype;

import com.superagent.task.harness.HarnessHost;
import com.superagent.task.harness.HarnessState;
import com.superagent.worktypes.WorkType;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the agent is told at each step of a work type, and the checks the platform runs on a written document. */
final class WorkTypePrompts {

    /** Where a step's result is kept in the task's state. */
    static final String OUT = "wt.out.";

    static final String CONFIRM = """


            这一步只整理、不往下做。把要用户确认的内容写清楚（几句话或一张小表），拿不准的地方给出你推荐的做法。\
            最后单独一行写：👉 下一步：回复「确认」""";

    static final String WORK_END = """


            只做这一步的事，做完就停：用几句话说明做了什么、得到了什么、存在了哪里（后面的步骤会用到）。\
            缺了只有用户能给的东西（资料、权限、关键决定）时，输出一行以 NEEDS_CONFIRMATION: 开头的问题，然后停下等用户答复。""";

    static final String EVIDENCE = """


            这一步要记证据日志：把每个发现记成一条证据，写进工作区的 notes/证据.md（后面平台用它核对数字和证据编号）。每条以\
            `### E编号 | 类型 | 要点` 开头，类型是 代码、命令、数字、文档 之一，下面写看到了什么；编号从 E1 起。例如：
            ### E1 | 代码 | src/main/java/demo/TaskService.java:120-131
            看到什么：建任务时按是否给了仓库选任务类型。
            ### E2 | 命令 | grep -rn "TenantContext.require" src/main | wc -l
            输出：14""";

    static final String EVIDENCE_AGAIN = "notes/证据.md 里没有找到证据条目。请按 `### E1 | 类型 | 要点` 的格式把这一步的发现写进 notes/证据.md，"
            + "每条下面写看到了什么，然后用一句话说明记了几条。";

    /** What each review perspective looks at; the ones that check facts also get the notes. */
    private static final Map<String, String> ROLES = Map.of(
            "editor", "编辑：结构顺不顺、读者能不能读下去、有没有凑篇幅的话和套话、有没有评价文档自己的话",
            "architect", "架构评审：方案和现状是否一致、备选方案是不是稻草人、风险有没有漏、技术上的说法站不站得住",
            "fact_checker", "事实核查：文中的数字、名字、引语、因果判断有没有出处，和下面的笔记对不对得上；对不上的算不满足",
            "verifier", "复核：技术说法有没有证据撑着，证据编号对不对得上证据日志，对代码的说法和代码一致吗",
            "reader", "目标读者：读完能不能明白要点，哪里看不懂、哪里读不下去",
            "implementer", "要照它动手或拍板的人：能不能直接开始，有哪些问题必须先问作者；挡路的问题超过 5 个算不满足");
    private static final Map<String, String> ROLE_NAMES = Map.of("editor", "编辑", "architect", "架构评审", "fact_checker", "事实核查",
            "verifier", "复核", "reader", "读者", "implementer", "实施者");

    static String roleName(String role) {
        return ROLE_NAMES.getOrDefault(role, role);
    }

    /** The perspective a reviewer takes (null: none in particular), with what it may look at. */
    static String role(String role, String repoRoot, String notes) {
        if (role == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n## 你这次的角度：").append(ROLES.getOrDefault(role, role)).append("\n")
                .append("逐条判断验收标准时，从这个角度看；这个角度发现的问题，写进不满足那一条的依据里。\n");
        if (repoRoot != null && (role.equals("architect") || role.equals("verifier"))) {
            sb.append("需要核对时，可以只读地查看代码仓库 ").append(repoRoot).append("（只用只读命令，不修改任何文件）。\n");
        }
        if (notes != null && !notes.isBlank() && (role.equals("fact_checker") || role.equals("verifier"))) {
            sb.append("\n## 作者的笔记和证据（核对用）\n").append(notes.length() > 30_000 ? notes.substring(0, 30_000) : notes).append("\n");
        }
        return sb.toString();
    }

    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}\\s+(.+?)\\s*$");

    private WorkTypePrompts() {
    }

    /** One step: where it sits in the whole, how it is done, the standards it follows and when it counts as done. */
    static String step(WorkType w, WorkType.Step def, Map<String, String> standards, String hint) {
        return step(w, def, standards, hint, null);
    }

    /** {@code repoRoot}: the local repository the work reads (read only), or null. */
    static String step(WorkType w, WorkType.Step def, Map<String, String> standards, String hint, String repoRoot) {
        StringBuilder sb = new StringBuilder();
        int index = w.steps().indexOf(def) + 1;
        if (index == 1) {
            sb.append("你按工作类型「").append(w.name()).append("」完成这个任务，一共 ").append(w.steps().size()).append(" 步：")
                    .append(String.join(" → ", w.steps().stream().map(WorkType.Step::name).toList()))
                    .append("。平台一步一步告诉你做什么，每次只做当前这一步。\n");
            if (!w.overview().isBlank()) {
                sb.append("\n").append(w.overview()).append("\n");
            }
        }
        sb.append("\n## 第 ").append(index).append(" 步：").append(def.name()).append("\n");
        if (repoRoot != null) {
            sb.append("（代码仓库在 `").append(repoRoot).append("`：只读，用只读命令查看，不要修改里面的任何文件。）\n");
        }
        String guide = w.guideFor(def);
        if (!guide.isBlank()) {
            sb.append(guide).append("\n");
        }
        if (!standards.isEmpty()) {
            sb.append("\n### 这一步要遵循的规范\n");
            standards.forEach((name, text) -> sb.append("\n#### 规范：").append(name).append("\n").append(text).append("\n"));
        }
        if (def.done() != null) {
            sb.append("\n### 怎么算做完\n").append(def.done()).append("\n");
        }
        if (hint != null && !hint.isBlank()) {
            sb.append("\n### 用户刚说的话（照着做）\n").append(hint.strip()).append("\n");
        }
        return sb.toString();
    }

    /** The writing step's closing words: what to hand over, the sections, and what the last review asked to change. */
    static String write(WorkType w, String revise) {
        StringBuilder sb = new StringBuilder("\n");
        if (revise != null && !revise.isBlank()) {
            sb.append("### 上一轮评审没通过的地方（这一轮先改这些）\n").append(revise.strip()).append("\n\n");
        }
        if (w.deliverable() != null) {
            sb.append("交付物：").append(w.deliverable()).append("。");
        }
        sb.append("用 file_write（文档）和 file_save（图片等文件）交付；改稿时改同一个文件（填 replace_id），不要另存一份。"
                + "交付后用几句话说明交付了什么。缺了只有用户能给的东西时，输出一行以 NEEDS_CONFIRMATION: 开头的问题再停下。");
        return sb.toString();
    }

    static String fix(List<String> issues) {
        StringBuilder sb = new StringBuilder("平台核对交付的东西，发现这些问题：\n");
        issues.forEach(i -> sb.append("- ").append(i).append("\n"));
        return sb.append("\n逐条改好，用同一个文件重新交付（file_write 填 replace_id），然后用一句话说明改了什么。").toString();
    }

    /** What the reviewer is told besides the checklist and the work: this work type's review guide. */
    static String review(WorkType w, WorkType.Step def) {
        String guide = w.guideFor(def);
        return "\n\n## 这类工作的评审要点（工作类型「" + w.name() + "」）\n" + (guide.isBlank() ? "按验收标准逐条判断。" : guide) + "\n";
    }

    /** The question the task waits on, with the answer that approves it as a button. */
    static String withConfirmButton(String ask) {
        String a = ask == null ? "" : ask.strip();
        return a.contains("下一步：回复") ? a : a + "\n\n👉 下一步：回复「确认」";
    }

    /** The newest Markdown (or other text) file the task handed over: the document the sections are checked in. */
    static String document(List<HarnessHost.Produced> produced) {
        return produced.stream().filter(p -> p.text() != null)
                .sorted(Comparator.comparing((HarnessHost.Produced p) -> !p.name().toLowerCase(Locale.ROOT).endsWith(".md")))
                .map(HarnessHost.Produced::text).findFirst().orElse(null);
    }

    /** Every required section has a heading that contains its name. */
    static HarnessState.PlatformCheck sections(List<List<String>> required, String document) {
        if (document == null) {
            return new HarnessState.PlatformCheck("必备小节", false, "没有找到交付的文档");
        }
        List<String> headings = new java.util.ArrayList<>();
        Matcher m = HEADING.matcher(document);
        while (m.find()) {
            headings.add(m.group(1));
        }
        List<String> missing = required.stream()
                .filter(any -> headings.stream().noneMatch(h -> any.stream().anyMatch(r -> h.contains(r.strip()))))
                .map(any -> String.join(" / ", any)).toList();
        return new HarnessState.PlatformCheck("必备小节", missing.isEmpty(), missing.isEmpty()
                ? required.size() + " 个必备小节都在" : "缺少：" + String.join("、", missing));
    }
}
