package com.superagent.orchestrator.advance;

import com.superagent.core.advancement.WaitKind;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.MessageRole;

import java.util.List;
import java.util.Locale;

/** What SuperAgent is asked when a task waits on its owner, and how its answer is read. No I/O. */
final class AdvancePrompts {

    static final int MAX_BRIEF = 8_000;
    static final int MAX_REQUIREMENT = 6_000;
    static final int MAX_MEMORY = 4_000;
    static final int MAX_MESSAGE = 1_500;
    static final int MAX_QUESTION = 6_000;
    /** What a plan's "yes" is sent as: every flow reads it as approval, with nothing else in it. */
    static final String APPROVE = "确认";
    /** A question's "go with what you recommend". */
    static final String TAKE_RECOMMENDATION = "按你推荐的做，继续";

    private AdvancePrompts() {
    }

    enum Choice { ANSWER, APPROVE, ESCALATE }

    /** {@code text}: what goes to the task (empty unless ANSWER). */
    record Decision(Choice choice, String reason, String text) {
    }

    record Materials(String owner, String title, String brief, String requirement, String memory, String step,
                     List<ChatMessage> recent, String question) {
    }

    static String prompt(WaitKind kind, Materials m) {
        String what = kind == WaitKind.CONFIRM_PLAN ? "任务做出了一份方案（规格、提纲或做法），停下来请他确认" : "任务做到一半停下来问了他一个问题";
        StringBuilder sb = new StringBuilder();
        sb.append("你是 ").append(m.owner()).append(" 的 SuperAgent，在他不在的时候替他推进任务。").append(what)
                .append("。判断你能不能根据下面的资料替他回答，能就直接给出回答，不能就交给他本人。\n\n");
        sb.append("可以替他回答：\n")
                .append("- 答案能从任务说明、需求、Agent 记忆或任务里已有的对话里找到，或者能合理推出；\n")
                .append("- Agent 给了推荐，推荐和任务说明不冲突；\n")
                .append("- 只是做法上的选择（格式、细节、先后顺序、命名），选最稳妥、不改变结果的那个；\n");
        if (kind == WaitKind.CONFIRM_PLAN) {
            sb.append("- 方案覆盖了任务说明要求的内容，没有多做也没有漏做：直接确认（APPROVE）；有小的偏差就写出要怎么改（ANSWER）。\n");
        }
        sb.append("\n必须交给他本人（ESCALATE）：\n")
                .append("- 需要他的账号、密码、密钥、授权、付款，或者只有他手上才有的资料；\n")
                .append("- 会改变任务范围或验收标准（多做、少做、换目标），或者资料里的说法互相矛盾；\n")
                .append("- 要对外发送、删除东西、做不可撤回的操作；\n")
                .append("- 问的是他个人的偏好或决定，而资料里没有记录；\n")
                .append("- 你没有把握。宁可交给他，也不要猜。\n\n");
        section(sb, "任务", m.title());
        section(sb, "任务说明", cut(m.brief(), MAX_BRIEF));
        section(sb, "关联的需求", cut(m.requirement(), MAX_REQUIREMENT));
        section(sb, "执行任务的 Agent 的记忆", cut(m.memory(), MAX_MEMORY));
        section(sb, "停在哪一步", m.step());
        if (m.recent() != null && !m.recent().isEmpty()) {
            sb.append("## 任务里最近的对话\n");
            for (ChatMessage msg : m.recent()) {
                sb.append(msg.role() == MessageRole.USER ? "【用户】" : "【Agent】").append(cut(msg.content(), MAX_MESSAGE)).append("\n");
            }
            sb.append("\n");
        }
        section(sb, kind == WaitKind.CONFIRM_PLAN ? "请他确认的方案" : "Agent 的问题", cut(m.question(), MAX_QUESTION));
        sb.append("只按下面的格式输出，不要别的内容：\n")
                .append("DECISION: ").append(kind == WaitKind.CONFIRM_PLAN ? "APPROVE、ANSWER 或 ESCALATE" : "ANSWER 或 ESCALATE").append("\n")
                .append("REASON: 一句话说明依据（引用资料里的哪一处），或者为什么必须交给他\n")
                .append("ANSWER:\n")
                .append("（只有 DECISION 是 ANSWER 时写：直接发给任务的回复，像他本人一样具体回答；要按 Agent 的推荐就写明选哪个）\n");
        return sb.toString();
    }

    /** Anything that isn't a clear, well-formed decision is handed to the person. */
    static Decision parse(WaitKind kind, String text) {
        if (text == null || text.isBlank()) {
            return new Decision(Choice.ESCALATE, "没有得到判断结果", "");
        }
        String decision = null;
        String reason = null;
        StringBuilder answer = null;
        for (String line : text.strip().split("\n", -1)) {
            String l = line.strip();
            String upper = l.toUpperCase(Locale.ROOT);
            if (answer == null && upper.startsWith("DECISION:")) {
                decision = l.substring("DECISION:".length()).strip().toUpperCase(Locale.ROOT);
            } else if (answer == null && upper.startsWith("REASON:")) {
                reason = l.substring("REASON:".length()).strip();
            } else if (answer == null && upper.startsWith("ANSWER:")) {
                answer = new StringBuilder(l.substring("ANSWER:".length()).strip());
            } else if (answer != null) {
                answer.append(answer.isEmpty() ? "" : "\n").append(line);
            }
        }
        String why = reason == null || reason.isBlank() ? "没有说明依据" : reason;
        if ("APPROVE".equals(decision)) {
            return new Decision(Choice.APPROVE, why, kind == WaitKind.CONFIRM_PLAN ? APPROVE : TAKE_RECOMMENDATION);
        }
        if ("ANSWER".equals(decision)) {
            String a = answer == null ? "" : answer.toString().strip();
            return a.isEmpty() ? new Decision(Choice.ESCALATE, "判断能回答，但没有给出回答", "")
                    : new Decision(Choice.ANSWER, why, a);
        }
        return new Decision(Choice.ESCALATE, "ESCALATE".equals(decision) ? why : "没读懂判断结果", "");
    }

    private static void section(StringBuilder sb, String title, String body) {
        if (body != null && !body.isBlank()) {
            sb.append("## ").append(title).append("\n").append(body.strip()).append("\n\n");
        }
    }

    static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…（后面省略）";
    }
}
