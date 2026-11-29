package com.superagent.cost.usage;

import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Once per company: turns Claude chat and task records an older version wrote as the conversation's running totals
 * back into what each turn used. Claude Code reports totals for the whole conversation; before the usage ledger those
 * were booked as the turn's own, so every turn re-counted all the ones before it and usage looked many times bigger.
 *
 * <p>Those records are the ones without a context figure (added together with the fix) whose every count is at least
 * the previous record's in the same conversation: a running total only grows, and a CLI that started over (a new
 * conversation) starts from zero again, which keeps its first record as is.
 */
@Component
class CumulativeUsageRepair {

    private static final Logger log = LoggerFactory.getLogger(CumulativeUsageRepair.class);
    static final String DONE = "usage.cumulative-repaired";
    private static final Set<String> SOURCES = Set.of("chat", "task", "superagent");

    private final CompanyService companies;
    private final UsageStore usage;
    private final SystemSettingStore settings;

    CumulativeUsageRepair(CompanyService companies, UsageStore usage, SystemSettingStore settings) {
        this.companies = companies;
        this.usage = usage;
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    void repairAll() {
        companies.forEach(this::repair);
    }

    /** Repairs the current company's records, once; returns how many changed. */
    int repair() {
        if (settings.all().containsKey(DONE)) {
            return 0;
        }
        List<UsageRecord> fixed = perTurn(usage.between(null, Instant.EPOCH, Instant.now()));
        fixed.forEach(usage::correct);
        settings.put(DONE, Instant.now().toString());
        if (!fixed.isEmpty()) {
            log.info("usage: {} records written as running totals turned into per-turn figures", fixed.size());
        }
        return fixed.size();
    }

    /** The records to correct, each with what its turn alone used. */
    static List<UsageRecord> perTurn(List<UsageRecord> all) {
        Map<String, List<UsageRecord>> byConversation = new LinkedHashMap<>();
        for (UsageRecord r : all) {
            if (!"claude".equals(r.cli()) || !SOURCES.contains(r.source()) || r.contextTokens() > 0) {
                continue;
            }
            String key = r.sessionId() != null ? "s:" + r.sessionId() : r.taskId() != null ? "t:" + r.taskId() : null;
            if (key != null) {
                byConversation.computeIfAbsent(key + "|" + r.model(), k -> new ArrayList<>()).add(r);
            }
        }
        List<UsageRecord> out = new ArrayList<>();
        for (List<UsageRecord> rows : byConversation.values()) {
            rows.sort(Comparator.comparing(UsageRecord::at));
            for (int i = 1; i < rows.size(); i++) {
                UsageRecord prev = rows.get(i - 1), cur = rows.get(i);
                if (runningTotal(prev, cur)) {
                    out.add(minus(cur, prev));
                }
            }
        }
        return out;
    }

    private static boolean runningTotal(UsageRecord prev, UsageRecord cur) {
        return cur.input() >= prev.input() && cur.cacheRead() >= prev.cacheRead() && cur.cacheWrite() >= prev.cacheWrite()
                && cur.cacheWrite1h() >= prev.cacheWrite1h() && cur.output() >= prev.output() && cur.reasoning() >= prev.reasoning()
                && notLess(cur.costUsd(), prev.costUsd()) && notLess(cur.cliCostUsd(), prev.cliCostUsd());
    }

    private static boolean notLess(Double cur, Double prev) {
        return cur == null || prev == null || cur >= prev;
    }

    private static UsageRecord minus(UsageRecord cur, UsageRecord prev) {
        return new UsageRecord(cur.id(), cur.at(), cur.user(), cur.source(), cur.agentId(), cur.taskId(), cur.sessionId(),
                cur.cli(), cur.model(), cur.input() - prev.input(), cur.cacheRead() - prev.cacheRead(),
                cur.cacheWrite() - prev.cacheWrite(), cur.cacheWrite1h() - prev.cacheWrite1h(), cur.output() - prev.output(),
                cur.reasoning() - prev.reasoning(), cur.contextTokens(), diff(cur.costUsd(), prev.costUsd()),
                diff(cur.cliCostUsd(), prev.cliCostUsd()));
    }

    private static Double diff(Double cur, Double prev) {
        return cur == null ? null : prev == null ? cur : cur - prev;
    }
}
