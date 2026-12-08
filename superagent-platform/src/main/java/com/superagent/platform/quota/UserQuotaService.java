package com.superagent.platform.quota;

import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.quota.UserQuotaStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.tenant.QuotaExceededException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each person's monthly quota, in USD: the company default (system settings) unless one is set apart for them. What
 * they spent is the month's usage records on them, priced. Used up, they can't start a new chat reply or task; what's
 * running finishes (so a little over is allowed). Reminders at 50, 80, 90 and 100%, once each a month.
 */
@Service
public class UserQuotaService {

    static final int[] LEVELS = {50, 80, 90, 100};
    /** Spend is summed from the usage records, so it's re-read at most this often per person. */
    private static final Duration FRESH = Duration.ofMinutes(1);

    /** {@code limitUsd} null = no limit; {@code own}: set apart for this person rather than the company default. */
    public record Status(String user, double usedUsd, Double limitUsd, boolean own, LocalDate resetsOn) {
        public boolean exhausted() {
            return limitUsd != null && usedUsd >= limitUsd;
        }

        public int percent() {
            return limitUsd == null || limitUsd <= 0 ? 0 : (int) Math.floor(100 * usedUsd / limitUsd);
        }
    }

    private record Spent(YearMonth month, double usd, Instant at) {
    }

    private final UsageStore usage;
    private final UserQuotaStore store;
    private final SettingsService settings;
    private final ApplicationEventPublisher events;
    private final ZoneId zone = ZoneId.systemDefault();
    private final Map<String, Spent> spent = new ConcurrentHashMap<>();

    public UserQuotaService(UsageStore usage, UserQuotaStore store, SettingsService settings, ApplicationEventPublisher events) {
        this.usage = usage;
        this.store = store;
        this.settings = settings;
        this.events = events;
    }

    public Status status(String user) {
        Double own = store.limits().get(user);
        double fallback = settings.userMonthlyQuotaUsd();
        Double limit = own != null ? (own < 0 ? null : own) : fallback > 0 ? fallback : null;
        YearMonth month = YearMonth.now(zone);
        return new Status(user, spentThisMonth(user, month, false), limit, own != null, month.plusMonths(1).atDay(1));
    }

    /** Every person's own limit (USD, -1 = no limit); those not listed follow the company default. */
    public Map<String, Double> ownLimits() {
        return store.limits();
    }

    /** What each person spent this month, read fresh: for the admin's user list. */
    public Map<String, Double> spentByUser() {
        YearMonth month = YearMonth.now(zone);
        Map<String, Double> out = new java.util.HashMap<>();
        usage.between(null, month.atDay(1).atStartOfDay(zone).toInstant(), Instant.now()).stream()
                .filter(r -> r.user() != null && r.costUsd() != null && !r.localAccount())
                .forEach(r -> out.merge(r.user(), r.costUsd(), Double::sum));
        return out;
    }

    /** Sets {@code user}'s own limit: USD, -1 for no limit, null to follow the company default again. */
    public Status setLimit(String user, Double usd) {
        if (usd != null && usd != UserQuotaStore.UNLIMITED && (usd < 0 || usd > 1_000_000)) {
            throw new IllegalArgumentException("额度要在 0 到 1000000 美元之间，或设为不限");
        }
        store.setLimit(user, usd);
        Status now = status(user);
        remind(now);
        return now;
    }

    /** Before a new chat reply or task: refused once the month's quota is used up. */
    public void checkCanStart(String user) {
        if (user == null) {
            return;
        }
        Status s = status(user);
        if (s.exhausted()) {
            throw new QuotaExceededException(String.format("本月额度已用完（$%.2f / $%.2f），%s 恢复；需要更多请联系管理员。",
                    s.usedUsd(), s.limitUsd(), s.resetsOn()));
        }
    }

    /** After a run was billed to {@code user}: their spend moved, so it's read again and any level crossed is told. */
    public void afterUsage(String user) {
        if (user == null) {
            return;
        }
        spentThisMonth(user, YearMonth.now(zone), true);
        remind(status(user));
    }

    private void remind(Status s) {
        if (s.limitUsd() == null || s.limitUsd() <= 0) {
            return;
        }
        int reached = 0;
        for (int level : LEVELS) {
            if (s.percent() >= level) {
                reached = level;
            }
        }
        // The highest level crossed only: someone jumping from 40% to 95% hears 90%, not three items at once.
        if (reached > 0 && store.markReminded(s.user(), YearMonth.now(zone).toString(), reached)) {
            events.publishEvent(new NoticeEvents.QuotaReached(s.user(), reached, s.usedUsd(), s.limitUsd(), s.resetsOn()));
        }
    }

    private double spentThisMonth(String user, YearMonth month, boolean fresh) {
        String key = TenantContext.require() + "/" + user;
        Instant now = Instant.now();
        Spent s = spent.get(key);
        if (fresh || s == null || !s.month().equals(month) || s.at().plus(FRESH).isBefore(now)) {
            double usd = usage.between(user, month.atDay(1).atStartOfDay(zone).toInstant(), now).stream()
                    .filter(r -> !r.localAccount()) // on their own sign-in, on their own computer: not the company's money
                    .map(UsageRecord::costUsd).filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum();
            s = new Spent(month, usd, now);
            spent.put(key, s);
        }
        return s.usd();
    }
}
