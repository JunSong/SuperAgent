package com.superagent.platform.tenant;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each company's limits: how many users, how many tasks running at once, how much model spend a month (USD). A
 * company's own setting wins over the configured default; 0 means unlimited (the default for all three).
 */
@Service
public class QuotaService {

    /** Spend is summed from the usage records, so it is re-read at most this often per company. */
    private static final Duration SPENT_FRESH = Duration.ofMinutes(1);

    public record Limits(int maxUsers, int maxRunningTasks, double monthlyBudgetUsd) {
    }

    private record Spent(YearMonth month, double usd, Instant at) {
    }

    private final CompanyStore companies;
    private final UsageStore usage;
    private final Limits defaults;
    private final Map<String, Spent> spent = new ConcurrentHashMap<>();

    /** Prices the month the way the usage page does; absent (tests): records as stored. */
    private org.springframework.beans.factory.ObjectProvider<com.superagent.core.usage.UsageSpend> pricedSpend;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPricedSpend(org.springframework.beans.factory.ObjectProvider<com.superagent.core.usage.UsageSpend> pricedSpend) {
        this.pricedSpend = pricedSpend;
    }

    public QuotaService(CompanyStore companies, UsageStore usage,
                        @Value("${superagent.tenant.quota.max-users:0}") int maxUsers,
                        @Value("${superagent.tenant.quota.max-running-tasks:0}") int maxRunningTasks,
                        @Value("${superagent.tenant.quota.monthly-budget-usd:0}") double monthlyBudgetUsd) {
        this.companies = companies;
        this.usage = usage;
        this.defaults = new Limits(maxUsers, maxRunningTasks, monthlyBudgetUsd);
    }

    /** The current company's limits. */
    public Limits limits() {
        Company c = companies.find(TenantContext.require()).orElse(null);
        if (c == null) {
            return defaults;
        }
        return new Limits(c.maxUsers() != null ? c.maxUsers() : defaults.maxUsers(),
                c.maxRunningTasks() != null ? c.maxRunningTasks() : defaults.maxRunningTasks(),
                c.monthlyBudgetUsd() != null ? c.monthlyBudgetUsd() : defaults.monthlyBudgetUsd());
    }

    /** Before adding a user: {@code users} is how many the company has now. */
    public void checkCanAddUser(int users) {
        int max = limits().maxUsers();
        if (max > 0 && users >= max) {
            throw new QuotaExceededException("公司的账号数已到上限（" + max + " 个）");
        }
    }

    /** Whether another task may start while {@code running} of the company's are running. */
    public boolean canStartTask(int running) {
        int max = limits().maxRunningTasks();
        return max <= 0 || running < max;
    }

    /** Before new model work (a task, a conversation turn): the month's budget must not be used up. */
    public void checkBudget() {
        double max = limits().monthlyBudgetUsd();
        if (max > 0 && spentThisMonthUsd() >= max) {
            throw new QuotaExceededException(String.format(
                    "公司本月的模型花费已到预算（$%.2f），下月恢复或请管理员调整预算", max));
        }
    }

    /** The company's model spend this month (USD), all its people and the system's own checks together. */
    public double spentThisMonthUsd() {
        String company = TenantContext.require();
        YearMonth month = YearMonth.now(ZoneOffset.UTC);
        Instant now = Instant.now();
        Spent s = spent.get(company);
        if (s == null || !s.month().equals(month) || s.at().plus(SPENT_FRESH).isBefore(now)) {
            Instant from = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
            com.superagent.core.usage.UsageSpend priced = pricedSpend == null ? null : pricedSpend.getIfAvailable();
            double usd = priced != null ? priced.spend(null, from, now)
                    : usage.between(null, from, now).stream()
                    // Gateway shadow rows are for reconciliation only — counting them would double-bill the company.
                    .filter(r -> !com.superagent.core.usage.UsageContext.SOURCE_GATEWAY.equals(r.source()))
                    .filter(r -> !r.localAccount()) // on an employee's own sign-in: not the company's
                    .map(UsageRecord::costUsd).filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum();
            s = new Spent(month, usd, now);
            spent.put(company, s);
        }
        return s.usd();
    }
}
