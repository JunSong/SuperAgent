package com.superagent.platform.tenant;

import com.superagent.api.settings.CompanyQuotaRequest;
import com.superagent.api.settings.CompanyStatusDto;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.UserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The company's state, quotas and where it stands now (accounts, running tasks, model spend this month). The quotas are
 * the company's own: its administrators set them.
 */
@Service
public class CompanyStatusService {

    private static final Logger log = LoggerFactory.getLogger(CompanyStatusService.class);

    private final CompanyStore companies;
    private final UserStore users;
    private final TaskStore tasks;
    private final QuotaService quotas;

    public CompanyStatusService(CompanyStore companies, UserStore users, TaskStore tasks, QuotaService quotas) {
        this.companies = companies;
        this.users = users;
        this.tasks = tasks;
        this.quotas = quotas;
    }

    private com.superagent.core.audit.AuditRecorder audit; // null in tests: nothing to record

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.superagent.core.audit.AuditRecorder audit) {
        this.audit = audit;
    }

    /** Saves the company's quota limits (0 = unlimited; the budget in USD); the administrators set them. */
    public CompanyStatusDto update(CompanyQuotaRequest request, String actor) {
        if (request == null || request.maxUsers() < 0 || request.maxRunningTasks() < 0
                || !(request.monthlyBudgetUsd() >= 0)) {
            throw new IllegalArgumentException("配额不能小于 0（0 表示不限）");
        }
        if (request.monthlyBudgetUsd() > 1_000_000) {
            throw new IllegalArgumentException("每月预算要在 0 到 1000000 美元之间");
        }
        String companyId = TenantContext.require();
        Company company = companies.find(companyId).orElseThrow(() -> new NotFoundException("Company not found"));
        companies.save(company.withLimits(request.maxUsers(), request.maxRunningTasks(), request.monthlyBudgetUsd()));
        if (audit != null && actor != null) {
            audit.record(actor, "company.quota", "company", companyId, company.name(),
                    "accounts=" + request.maxUsers() + ", runningTasks=" + request.maxRunningTasks()
                            + ", monthlyBudgetUsd=" + request.monthlyBudgetUsd());
        }
        return status();
    }

    public CompanyStatusDto status() {
        String companyId = TenantContext.require();
        Company company = companies.find(companyId).orElse(null);
        QuotaService.Limits limits = quotas.limits();
        int userCount = users.listUsers().size();
        int running = (int) tasks.listTasks().stream().filter(t -> t.status() == TaskStatus.RUNNING).count();
        double spent = 0;
        try {
            spent = quotas.spentThisMonthUsd();
        } catch (RuntimeException e) {
            log.warn("company status: model spend unavailable for {}: {}", companyId, e.toString());
        }
        return new CompanyStatusDto(company != null && company.enabled(), limits.maxUsers(),
                limits.maxRunningTasks(), limits.monthlyBudgetUsd(), userCount, running, spent);
    }
}
