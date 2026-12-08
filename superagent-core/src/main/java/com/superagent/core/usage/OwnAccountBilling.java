package com.superagent.core.usage;

/**
 * Whether runs on an employee's computer, on the account its CLI is signed in to there, are the company's spend: a
 * company setting, on by default (the company usually gave each employee that account, for its own work). On: they
 * are priced and counted like any other run (quotas, budgets, the month's spend). Off: tokens only, theirs.
 */
public interface OwnAccountBilling {

    boolean companyPays();
}
