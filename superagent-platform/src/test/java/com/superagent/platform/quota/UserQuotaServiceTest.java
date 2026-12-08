package com.superagent.platform.quota;

import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.quota.UserQuotaStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.tenant.QuotaExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A person's monthly quota: the company default or their own, used up stops new work, reminders once per level. */
class UserQuotaServiceTest {

    private final List<UsageRecord> records = new ArrayList<>();
    private final Map<String, Double> own = new HashMap<>();
    private final Set<String> reminded = new HashSet<>();
    private final List<Object> told = new ArrayList<>();
    private final SettingsService settings = mock(SettingsService.class);
    private UserQuotaService quotas;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        UsageStore usage = new UsageStore() {
            @Override public void save(UsageRecord r) { records.add(r); }
            @Override public UsageRecord latestChatTurn(String sessionId) { return null; }
            @Override public List<UsageRecord> forTask(String taskId) { return List.of(); }
            @Override public List<UsageRecord> between(String user, Instant from, Instant to) {
                return records.stream().filter(r -> user == null || user.equals(r.user())).toList();
            }
        };
        UserQuotaStore store = new UserQuotaStore() {
            @Override public Map<String, Double> limits() { return Map.copyOf(own); }
            @Override public void setLimit(String userId, Double usd) { if (usd == null) own.remove(userId); else own.put(userId, usd); }
            @Override public boolean markReminded(String userId, String month, int percent) {
                return reminded.add(userId + "|" + month + "|" + percent);
            }
        };
        when(settings.userMonthlyQuotaUsd()).thenReturn(50.0);
        quotas = new UserQuotaService(usage, store, settings, told::add);
    }

    @AfterEach
    void leave() {
        TenantContext.clear();
    }

    private void spend(String user, double usd) {
        records.add(new UsageRecord("r" + records.size(), Instant.now(), user, "chat", null, null, null, "claude", "opus",
                0, 0, 0, 0, 0, 0, 0, usd, null));
        quotas.afterUsage(user);
    }

    @Test
    void theDefaultOrOwnLimitStopsNewWorkAndRemindsOncePerLevel() {
        spend("ada", 26);   // 52%
        spend("ada", 15);   // 82%
        spend("ada", 0.5);  // 83%: no new level
        assertThat(told).extracting(e -> ((NoticeEvents.QuotaReached) e).percent()).containsExactly(50, 80);
        quotas.checkCanStart("ada");

        spend("ada", 9);    // $50.5: used up, and told so
        assertThat(((NoticeEvents.QuotaReached) told.get(told.size() - 1)).percent()).isEqualTo(100);
        assertThatThrownBy(() -> quotas.checkCanStart("ada")).isInstanceOf(QuotaExceededException.class)
                .hasMessageContaining("本月额度已用完");

        // Her own limit, set by an admin, beats the default; "no limit" lets anything through.
        assertThat(quotas.setLimit("ada", 100.0).exhausted()).isFalse();
        quotas.checkCanStart("ada");
        assertThat(quotas.setLimit("bob", UserQuotaStore.UNLIMITED).limitUsd()).isNull();
        spend("bob", 1000);
        quotas.checkCanStart("bob");
        assertThat(quotas.setLimit("ada", null).own()).isFalse(); // back on the company default
        assertThatThrownBy(() -> quotas.setLimit("ada", -5.0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void whatRanOnTheirOwnAccountIsNotTheCompanysToLimit() {
        records.add(new UsageRecord("own", Instant.now(), "ada", "chat", null, null, null, "claude", "opus",
                0, 0, 0, 0, 0, 0, 0, 500.0, null, null, null, null, 0, 0, 0, "ok", null, UsageRecord.LOCAL));
        spend("ada", 10);
        assertThat(quotas.status("ada").usedUsd()).isEqualTo(10.0);
        assertThat(quotas.spentByUser()).containsEntry("ada", 10.0);
        quotas.checkCanStart("ada");
    }

    @Test
    void noDefaultMeansNoLimit() {
        when(settings.userMonthlyQuotaUsd()).thenReturn(0.0);
        spend("ada", 10_000);
        quotas.checkCanStart("ada");
        assertThat(told).isEmpty();
    }
}
