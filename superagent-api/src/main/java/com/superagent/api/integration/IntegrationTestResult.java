package com.superagent.api.integration;

/** Whether an integration's credentials work, and the provider's reason when they don't. */
public record IntegrationTestResult(boolean ok, String error) {
}
