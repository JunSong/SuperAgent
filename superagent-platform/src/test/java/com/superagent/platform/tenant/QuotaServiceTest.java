package com.superagent.platform.tenant;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QuotaServiceTest {

    @Test
    void aCompanysOwnLimitsWinOverTheDefaultsAndZeroMeansUnlimited() {
        Map<String, Company> rows = new ConcurrentHashMap<>();
        rows.put("acme", new Company("acme", "Acme", true, null, 2, 0, 100.0, null, null));
        rows.put("beta", new Company("beta", "Beta", true, null, null, null, null, null, null));
        CompanyStore companies = new CompanyStore() {
            @Override public List<Company> list() { return List.copyOf(rows.values()); }
            @Override public Optional<Company> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public Company save(Company c) { rows.put(c.id(), c); return c; }
        };
        List<UsageRecord> used = new ArrayList<>();
        UsageStore usage = new UsageStore() {
            @Override public void save(UsageRecord r) { used.add(r); }
            @Override public UsageRecord latestChatTurn(String sessionId) { return null; }
            @Override public List<UsageRecord> forTask(String taskId) { return List.of(); }
            @Override public List<UsageRecord> between(String user, Instant from, Instant to) {
                return used.stream().filter(r -> !r.at().isBefore(from) && r.at().isBefore(to)).toList();
            }
        };
        used.add(record(Instant.now().minus(40, ChronoUnit.DAYS), 500.0)); // an earlier month doesn't count
        used.add(record(Instant.now().minusSeconds(5), 120.0));
        QuotaService quotas = new QuotaService(companies, usage, 10, 3, 0);

        TenantContext.run("acme", () -> {
            quotas.checkCanAddUser(1);
            assertThatThrownBy(() -> quotas.checkCanAddUser(2)).isInstanceOf(QuotaExceededException.class);
            assertThat(quotas.canStartTask(100)).isTrue(); // its own 0: unlimited, over the default 3
            assertThatThrownBy(quotas::checkBudget).isInstanceOf(QuotaExceededException.class);
        });
        TenantContext.run("beta", () -> {
            quotas.checkCanAddUser(9);
            assertThat(quotas.canStartTask(2)).isTrue();
            assertThat(quotas.canStartTask(3)).isFalse(); // the default
            quotas.checkBudget(); // default 0: unlimited
        });
    }

    @Test
    void gatewayShadowRowsDoNotCountTowardsTheBudget() {
        Map<String, Company> rows = new ConcurrentHashMap<>();
        rows.put("acme", new Company("acme", "Acme", true, null, null, null, 10.0, null, null));
        CompanyStore companies = new CompanyStore() {
            @Override public List<Company> list() { return List.copyOf(rows.values()); }
            @Override public Optional<Company> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public Company save(Company c) { rows.put(c.id(), c); return c; }
        };
        List<UsageRecord> used = new ArrayList<>();
        UsageStore usage = new UsageStore() {
            @Override public void save(UsageRecord r) { used.add(r); }
            @Override public UsageRecord latestChatTurn(String sessionId) { return null; }
            @Override public List<UsageRecord> forTask(String taskId) { return List.of(); }
            @Override public List<UsageRecord> between(String user, Instant from, Instant to) {
                return used.stream().filter(r -> !r.at().isBefore(from) && r.at().isBefore(to)).toList();
            }
        };
        String runId = "run-1";
        used.add(new UsageRecord("cli", Instant.now(), "ada", UsageContext.SOURCE_CHAT, null, null, null,
                "deepseek", "m", 600, 0, 0, 0, 0, 0, 0, 6.0, null, null, null, null, 0, 0, 0, null, runId));
        used.add(new UsageRecord("gw", Instant.now(), "ada", UsageContext.SOURCE_GATEWAY, null, null, null,
                "deepseek", "m", 600, 0, 0, 0, 0, 0, 0, 6.0, null, null, null, null, 0, 0, 0, null, runId));
        QuotaService quotas = new QuotaService(companies, usage, 0, 0, 10.0);

        TenantContext.run("acme", () -> {
            assertThat(quotas.spentThisMonthUsd()).isEqualTo(6.0);
            quotas.checkBudget(); // under the $10 budget
            used.add(new UsageRecord("cli2", Instant.now(), "ada", UsageContext.SOURCE_CHAT, null, null, null,
                    "deepseek", "m", 400, 0, 0, 0, 0, 0, 0, 4.0, null, null, null, null, 0, 0, 0, null, "run-2"));
            // Cache may still hold 6.0 until SPENT_FRESH elapses; force refresh by waiting is awkward —
            // construct a fresh service to read the new total.
            QuotaService fresh = new QuotaService(companies, usage, 0, 0, 10.0);
            assertThat(fresh.spentThisMonthUsd()).isEqualTo(10.0);
            assertThatThrownBy(fresh::checkBudget).isInstanceOf(QuotaExceededException.class);
        });
    }

    private static UsageRecord record(Instant at, double costUsd) {
        return new UsageRecord("u" + at.toEpochMilli(), at, "ada", "chat", null, null, null, "claude", "m", 100, 0, 0, 0,
                0, 0, 0, costUsd, null);
    }
}
