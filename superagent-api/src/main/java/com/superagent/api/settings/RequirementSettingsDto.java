package com.superagent.api.settings;

/**
 * Where the company manages its requirements: built in (SuperAgent's own requirement space) or in an external
 * platform reached through a connector. {@code connectorId} / {@code connectorName}: the Jira or Confluence
 * connector when external, null otherwise.
 */
public record RequirementSettingsDto(String mode, String connectorId, String connectorName) {
}
