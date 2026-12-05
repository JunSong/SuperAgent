package com.superagent.api.settings;

import java.time.Instant;

/** One admin configuration change: which area, which field, and the value before and after. */
public record SettingsChangeDto(
        String id,
        String actor,
        String area,
        String field,
        String oldValue,
        String newValue,
        Instant at) {
}
