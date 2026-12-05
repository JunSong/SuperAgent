package com.superagent.core.settings;

import java.time.Instant;

/** One item an admin changed: which area of the settings it belongs to, the field, and the value before and after. */
public record SettingsChangeLog(
        String id,
        String actor,
        String area,
        String field,
        String oldValue,
        String newValue,
        Instant changedAt) {
}
