package com.superagent.platform.tenant;

import com.superagent.api.settings.CompanyQuotaRequest;
import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The company's administrators set its own quotas; 0 means unlimited. */
class CompanyStatusServiceTest {

    private final CompanyStore companies = mock(CompanyStore.class);
    private final UserStore users = mock(UserStore.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final QuotaService quotas = mock(QuotaService.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final Company company = new Company("acme", "Acme", true, null, Instant.now(), Instant.now());
    private CompanyStatusService status;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        when(companies.find("acme")).thenReturn(Optional.of(company));
        when(quotas.limits()).thenReturn(new QuotaService.Limits(0, 0, 0));
        status = new CompanyStatusService(companies, users, tasks, quotas);
        status.setAudit(audit);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void administratorsSaveTheCompanyQuotas() {
        when(companies.save(any())).thenAnswer(i -> i.getArgument(0));

        status.update(new CompanyQuotaRequest(50, 4, 2000.0), "admin");

        org.mockito.ArgumentCaptor<Company> saved = org.mockito.ArgumentCaptor.forClass(Company.class);
        verify(companies).save(saved.capture());
        assertThat(saved.getValue().maxUsers()).isEqualTo(50);
        assertThat(saved.getValue().maxRunningTasks()).isEqualTo(4);
        assertThat(saved.getValue().monthlyBudgetUsd()).isEqualTo(2000.0);
        verify(audit).record("admin", "company.quota", "company", "acme", "Acme",
                "accounts=50, runningTasks=4, monthlyBudgetUsd=2000.0");
    }

    @Test
    void aNegativeQuotaIsRefused() {
        assertThatThrownBy(() -> status.update(new CompanyQuotaRequest(-1, 0, 0), "admin"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> status.update(new CompanyQuotaRequest(1, 1, -0.5), "admin"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(companies, org.mockito.Mockito.never()).save(any());
    }
}
