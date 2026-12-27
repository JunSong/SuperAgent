package com.superagent.api.integration;

import java.util.List;

/**
 * One outside system's company-wide settings, for administrators. Secret fields never carry their value,
 * only whether one is stored. {@code callbackUrl} is what to register at the provider (null when it has none).
 * {@code status} / {@code lastError} report a live connection (Feishu): connecting | connected | error.
 * {@code kind}: {@code suite} for the office suites the organisation follows (their own page), {@code app} for
 * everything else (the Integrations page).
 */
public record IntegrationDto(
        String key,
        String name,
        String kind,
        boolean enabled,
        boolean configured,
        String callbackUrl,
        String status,
        String lastError,
        List<Field> fields,
        String mode,
        List<String> modes) {

    /**
     * {@code options}: the values a choice can take (shown as a select); empty for free text.
     * {@code required}: needed before the integration can be enabled.
     */
    public record Field(String key, String label, boolean secret, String value, boolean set, List<Option> options,
                        boolean required) {
    }

    public record Option(String value, String label) {
    }
}
