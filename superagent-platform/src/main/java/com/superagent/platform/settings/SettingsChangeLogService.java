package com.superagent.platform.settings;

import com.superagent.core.settings.SettingsChangeLog;
import com.superagent.core.settings.SettingsChangeLogStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The company's log of admin configuration changes: one entry per changed item, with who changed it and the value
 * before and after. Every settings page records through here; the Change log tab reads it back.
 */
@Service
public class SettingsChangeLogService {

    private static final Logger log = LoggerFactory.getLogger(SettingsChangeLogService.class);
    private static final int VALUE_CHARS = 500;
    /** A field whose name says it could carry a secret: its values are never written down, whatever the caller passed. */
    private static final java.util.regex.Pattern SECRET_FIELD =
            java.util.regex.Pattern.compile("(?i).*(key|token|secret|password|credential|authorization).*");

    private final SettingsChangeLogStore store;

    public SettingsChangeLogService(SettingsChangeLogStore store) {
        this.store = store;
    }

    /** Records a change; a null or unchanged value records nothing. */
    public void record(String actor, String area, String field, Object before, Object after) {
        if (after == null) {
            return;
        }
        String old = before == null ? "" : String.valueOf(before);
        String now = String.valueOf(after);
        if (old.equals(now)) {
            return;
        }
        SettingsChangeLog entry = new SettingsChangeLog(UUID.randomUUID().toString(),
                actor == null || actor.isBlank() ? "admin" : actor, area, field, shown(field, old), shown(field, now),
                Instant.now());
        store.append(entry);
        log.info("settings changed by {}: {} {} {} -> {}", entry.actor(), area, field, entry.oldValue(), entry.newValue());
    }

    /** Newest first; {@code area} null lists every area. */
    public List<SettingsChangeLog> recent(String area, int limit) {
        return store.listRecent(area == null || area.isBlank() ? null : area.strip(), Math.min(Math.max(1, limit), 500));
    }

    /** What may be kept and logged: a secret-looking field's value is marked, not copied; booleans stay readable. */
    private static String shown(String field, String value) {
        boolean booleanish = "true".equals(value) || "false".equals(value) || value.isEmpty();
        return SECRET_FIELD.matcher(field).matches() && !booleanish ? "[redacted]" : clip(value);
    }

    private static String clip(String v) {
        return v.length() <= VALUE_CHARS ? v : v.substring(0, VALUE_CHARS);
    }
}
