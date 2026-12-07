package com.superagent.core.tenant;

/**
 * Published when an employee leaves their company (their account is disabled or deleted), inside that company's
 * {@link TenantContext}: what was kept for them elsewhere (their workspaces and CLI caches on the Workers) goes.
 */
public record EmployeeLeft(String companyId, String userId) {
}
