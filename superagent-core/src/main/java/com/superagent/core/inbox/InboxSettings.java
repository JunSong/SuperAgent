package com.superagent.core.inbox;

import java.time.LocalTime;
import java.util.Map;

/**
 * The company's inbox settings, as an administrator sets them: how long a conversation has to stay quiet before its
 * messages are handled (a sentence still being typed is no context), when the daily digest goes out, and which
 * deterministic signals raise a message's floor.
 */
public final class InboxSettings {

    public static final String QUIET_MINUTES = "inbox.quiet-minutes";
    public static final String DIGEST_TIME = "inbox.digest-time";
    /** A private message must be at least a notice; off lets the model keep it as a record. */
    public static final String UPGRADE_NOTIFY = "inbox.upgrade-notify";
    /** A request addressed to the owner with a deadline must be at least a to-do. */
    public static final String UPGRADE_TODO = "inbox.upgrade-todo";

    public static final int DEFAULT_QUIET_MINUTES = 30;
    public static final String DEFAULT_DIGEST_TIME = "09:00";

    private InboxSettings() {
    }

    /** The saved floor rules; both default on. */
    public static boolean upgradeNotify(Map<String, String> all) {
        return bool(all, UPGRADE_NOTIFY);
    }

    public static boolean upgradeTodo(Map<String, String> all) {
        return bool(all, UPGRADE_TODO);
    }

    private static boolean bool(Map<String, String> all, String key) {
        String raw = all == null ? null : all.get(key);
        return raw == null || raw.isBlank() || Boolean.parseBoolean(raw.strip());
    }

    /** The saved quiet window; the default when unset or unreadable (1–240 minutes). */
    public static int quietMinutes(Map<String, String> all) {
        String raw = all == null ? null : all.get(QUIET_MINUTES);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_QUIET_MINUTES;
        }
        try {
            int minutes = Integer.parseInt(raw.strip());
            return minutes >= 1 && minutes <= 240 ? minutes : DEFAULT_QUIET_MINUTES;
        } catch (NumberFormatException e) {
            return DEFAULT_QUIET_MINUTES;
        }
    }

    /** The saved digest time; the default when unset or unreadable. */
    public static LocalTime digestTime(Map<String, String> all) {
        String raw = all == null ? null : all.get(DIGEST_TIME);
        try {
            return raw == null || raw.isBlank() ? LocalTime.parse(DEFAULT_DIGEST_TIME) : LocalTime.parse(raw.strip());
        } catch (RuntimeException e) {
            return LocalTime.parse(DEFAULT_DIGEST_TIME);
        }
    }

    /** {@code hh:mm} as an administrator types it; null for blank; throws for anything else. */
    public static String checkDigestTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(raw.strip()).toString();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("每日汇总时间要写成 HH:mm，比如 09:00");
        }
    }
}
