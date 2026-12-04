package com.superagent.core.inbox;

import java.util.List;
import java.util.Locale;

/**
 * The deterministic floor for a message: the least it must become, whatever the model decides beyond it. Cheap,
 * explainable rules run before the model so a manager's private note or an addressed request with a deadline is
 * never quietly filed away; the model still chooses where above the floor it lands.
 *
 * <p>Kept beside triage: this reads the same fields triage set (priority, chat type, whether the message is
 * addressed to the owner) plus a deadline cue in the text. Toggles live in {@link InboxSettings}.
 */
public final class UpgradeRules {

    public enum Floor {
        RECORD("记录"), NOTIFY("通知"), TODO("待办");
        private final String label;
        Floor(String label) { this.label = label; }
        public String label() { return label; }
    }

    public record Result(Floor floor, String reason) {
        static final Result NONE = new Result(Floor.RECORD, null);
    }

    private static final List<String> DEADLINE_WORDS = List.of("今天", "今晚", "明天", "本周", "截止", "之前完成", "前完成",
            "deadline", "eod", "due");

    private UpgradeRules() {
    }

    public static Result floor(InboxEvent e, boolean notifyOnPrivate, boolean todoOnDeadline) {
        if (e == null || e.priority() == EventPriority.IGNORE || e.handling() != null) {
            return Result.NONE; // already dealt with: later messages must not raise the same thing again
        }
        String text = e.text() == null ? "" : e.text().toLowerCase(Locale.ROOT);
        if (todoOnDeadline && e.mentionsMe() && hasDeadline(text)) {
            return new Result(Floor.TODO, "明确要求 + 截止时间");
        }
        if (notifyOnPrivate && "p2p".equals(e.chatType())) {
            return new Result(Floor.NOTIFY, e.priority() == EventPriority.P0 ? "紧急私聊" : "私聊");
        }
        if (e.priority() == EventPriority.P0) {
            return new Result(Floor.NOTIFY, "紧急");
        }
        return Result.NONE;
    }

    private static boolean hasDeadline(String text) {
        return DEADLINE_WORDS.stream().anyMatch(text::contains);
    }
}
