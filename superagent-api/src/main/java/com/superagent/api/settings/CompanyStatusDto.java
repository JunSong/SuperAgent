package com.superagent.api.settings;

/**
 * A company's state and limits; its administrators set the limits, {@code 0} means unlimited. The budget is in
 * US dollars. {@code users} / {@code runningTasks} / {@code spentThisMonthUsd} are where the company stands now.
 */
public record CompanyStatusDto(
        boolean enabled,
        int maxUsers,
        int maxRunningTasks,
        double monthlyBudgetUsd,
        int users,
        int runningTasks,
        double spentThisMonthUsd) {
}
