package com.superagent.api.settings;

/** The company's own quota limits, set by its administrators: 0 means unlimited. */
public record CompanyQuotaRequest(int maxUsers, int maxRunningTasks, double monthlyBudgetUsd) {
}
