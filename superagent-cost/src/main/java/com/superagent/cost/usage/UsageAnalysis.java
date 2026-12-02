package com.superagent.cost.usage;

import com.superagent.api.usage.UsageDtos;
import com.superagent.core.usage.RunMeter;
import com.superagent.core.usage.UsageRecord;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Reads a period's usage for the people paying for it: where the money went, the dearest replies and task turns with
 * why each cost that much, and what to change. Rules only, no model: every figure traces back to the records.
 */
final class UsageAnalysis {

    /** Past these a reply or turn is worth a look: every tool call re-reads the whole conversation. */
    static final int MANY_CALLS = 40;
    static final long BIG_CONTEXT = 200_000;
    /** A reply that barely used tools and wrote little: the kind of work a standard model does as well. */
    static final int SIMPLE_TOOLS = 3;
    static final long SIMPLE_OUTPUT = 3_000;
    static final int TOP = 10;

    /** What the analysis needs from outside: names, each model's tier, and a cheaper model's price for the same work. */
    interface Lookup {
        String agentName(String agentId);

        String taskTitle(String taskId);

        /** The task's kind (coding, general, a work type…): tasks are only compared with their own kind. */
        String taskKind(String taskId);

        String userName(String user);

        String projectName(String projectId);

        /** basic / standard / advanced, or null when the model isn't on the company's list. */
        String tier(String model);

        /** The standard model replies would move to, or null when there's none. */
        String standardModel();

        /** What {@code r}'s tokens would have cost on {@link #standardModel()}, or null when unknown. */
        Double onStandard(UsageRecord r);
    }

    private UsageAnalysis() {
    }

    /** {@code records}: the period's, people's only (not the system's checks); {@code previous}: the period before. */
    static UsageDtos.Analysis analyze(List<UsageRecord> records, List<UsageRecord> previous, double systemCost, Lookup look) {
        return analyze(records, previous, systemCost, look, false);
    }

    /** {@code company}: the company view, with a row per person. */
    static UsageDtos.Analysis analyze(List<UsageRecord> records, List<UsageRecord> previous, double systemCost, Lookup look,
                                      boolean company) {
        double all = cost(records);
        List<Turn> turns = turns(records);
        List<Turn> replies = turns.stream().filter(t -> !t.task()).toList();

        List<UsageDtos.Spend> top = topSpends(turns, look);

        List<UsageDtos.Insight> insights = new ArrayList<>();
        List<Turn> many = turns.stream().filter(t -> t.calls() >= MANY_CALLS).toList();
        add(insights, "many_calls", many, all, null, null);
        List<Turn> big = turns.stream().filter(t -> t.context() >= BIG_CONTEXT && t.calls() < MANY_CALLS).toList();
        add(insights, "big_context", big, all, null, null);
        List<Turn> pricey = replies.stream().filter(t -> pricey(t, look)).toList();
        Double saving = null;
        if (!pricey.isEmpty()) {
            double cheaper = 0;
            boolean known = true;
            for (Turn t : pricey) {
                for (UsageRecord r : t.records()) {
                    Double c = look.onStandard(r);
                    if (c == null) {
                        known = false;
                    } else {
                        cheaper += c;
                    }
                }
            }
            saving = known ? Math.max(0, cost(pricey) - cheaper) : null;
        }
        add(insights, "pricey_simple", pricey, all, saving, look.standardModel());
        List<Turn> stopped = turns.stream().filter(t -> RunMeter.STOPPED.equals(t.outcome()) || RunMeter.ERROR.equals(t.outcome())).toList();
        add(insights, "stopped", stopped, all, null, null);
        cacheChurn(replies, all).ifPresent(insights::add);
        costlyTasks(records, all, look).ifPresent(insights::add);
        rising(records, previous, all, look).ifPresent(insights::add);
        if (systemCost > 0 && systemCost / (all + systemCost) > 0.1) {
            insights.add(new UsageDtos.Insight("system", 0, systemCost, systemCost / (all + systemCost), null, null));
        }
        insights.sort(Comparator.comparing((UsageDtos.Insight i) -> i.costUsd() == null ? 0 : i.costUsd()).reversed());

        int taskCount = (int) records.stream().map(UsageRecord::taskId).filter(Objects::nonNull).distinct().count();
        double taskCost = cost(records.stream().filter(r -> r.taskId() != null).toList());
        long inputAll = records.stream().mapToLong(r -> r.input() + r.cacheRead() + r.cacheWrite()).sum();
        long read = records.stream().mapToLong(UsageRecord::cacheRead).sum();
        double advanced = cost(records.stream().filter(r -> "advanced".equals(look.tier(r.model()))).toList());
        UsageDtos.Metrics metrics = new UsageDtos.Metrics(replies.size(),
                replies.isEmpty() ? null : cost(replies) / replies.size(), taskCount,
                taskCount == 0 ? null : taskCost / taskCount, inputAll == 0 ? 0 : (double) read / inputAll,
                all == 0 ? 0 : advanced / all);
        return new UsageDtos.Analysis(TokenUsageService.totalOf(previous), group(records, UsageRecord::source, s -> s),
                group(records, r -> r.projectId() == null ? "" : r.projectId(), p -> p.isEmpty() ? "" : look.projectName(p)),
                top, insights, metrics, company ? people(records, previous, look) : List.of());
    }

    /** The company view's people: each person's spend and how it went, dearest first. */
    static List<UsageDtos.Person> people(List<UsageRecord> records, List<UsageRecord> previous, Lookup look) {
        Map<String, List<UsageRecord>> byUser = new LinkedHashMap<>();
        records.stream().filter(r -> r.user() != null).forEach(r -> byUser.computeIfAbsent(r.user(), k -> new ArrayList<>()).add(r));
        Map<String, Double> before = costBy(previous, UsageRecord::user);
        List<UsageDtos.Person> out = new ArrayList<>();
        byUser.forEach((user, rows) -> {
            double usd = cost(rows);
            List<Turn> turns = turns(rows);
            List<Turn> replies = turns.stream().filter(t -> !t.task()).toList();
            List<UsageRecord> taskRows = rows.stream().filter(r -> r.taskId() != null).toList();
            int tasks = (int) taskRows.stream().map(UsageRecord::taskId).distinct().count();
            Map<String, Double> byAgent = costBy(rows, UsageRecord::agentId);
            Map.Entry<String, Double> top = byAgent.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
            double advanced = cost(rows.stream().filter(r -> "advanced".equals(look.tier(r.model()))).toList());
            out.add(new UsageDtos.Person(user, look.userName(user), usd, before.get(user),
                    rows.stream().mapToLong(UsageRecord::total).sum(), replies.size(),
                    replies.isEmpty() ? null : cost(replies) / replies.size(), tasks, tasks == 0 ? null : cost(taskRows) / tasks,
                    top == null ? null : look.agentName(top.getKey()), top == null || usd == 0 ? 0 : top.getValue() / usd,
                    (int) turns.stream().filter(t -> t.calls() >= MANY_CALLS || t.context() >= BIG_CONTEXT).count(),
                    usd == 0 ? 0 : advanced / usd,
                    rows.stream().map(UsageRecord::at).max(Comparator.naturalOrder()).orElse(null)));
        });
        out.sort(Comparator.comparing((UsageDtos.Person p) -> p.costUsd() == null ? 0 : p.costUsd()).reversed());
        return out;
    }

    /** One reply (or task turn): its records, whatever models and retries it took. */
    record Turn(String key, boolean task, List<UsageRecord> records) {
        double cost() {
            return UsageAnalysis.cost(records);
        }

        int calls() {
            return Math.max(records.stream().mapToInt(UsageRecord::requests).sum(),
                    records.stream().mapToInt(UsageRecord::toolCalls).sum());
        }

        long context() {
            return records.stream().mapToLong(UsageRecord::contextTokens).max().orElse(0);
        }

        long output() {
            return records.stream().mapToLong(UsageRecord::output).sum();
        }

        String outcome() {
            return records.get(records.size() - 1).outcome();
        }

        UsageRecord first() {
            return records.get(0);
        }
    }

    /**
     * The period's replies and task turns. A record kept before turns were tracked is a turn of its own (one record
     * was one run); the model's own small jobs (choosing a task's model, tagging…) aren't turns.
     */
    static List<Turn> turns(List<UsageRecord> records) {
        Map<String, List<UsageRecord>> by = new LinkedHashMap<>();
        for (UsageRecord r : records) {
            boolean reply = "chat".equals(r.source()) || "superagent".equals(r.source());
            boolean task = "task".equals(r.source());
            if (!reply && !task) {
                continue;
            }
            String key = (task ? "t:" : "r:") + (r.messageId() != null ? r.messageId() : r.id());
            by.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        List<Turn> out = new ArrayList<>();
        by.forEach((k, list) -> out.add(new Turn(k, k.startsWith("t:"), list)));
        return out;
    }

    private static boolean pricey(Turn t, Lookup look) {
        // Only replies whose tools were counted: an older record says 0 calls whatever it did.
        return t.records().stream().allMatch(r -> r.outcome() != null)
                && "advanced".equals(look.tier(t.first().model())) && look.standardModel() != null
                && t.records().stream().mapToInt(UsageRecord::toolCalls).sum() <= SIMPLE_TOOLS && t.output() < SIMPLE_OUTPUT
                && t.calls() < MANY_CALLS;
    }

    /**
     * The dearest rows: one per agent (its replies added up), one per task (its turns added up); a reply that has no
     * agent to go under (an older record) stays on its own. The list is about where the money went, not the rounds.
     */
    private static List<UsageDtos.Spend> topSpends(List<Turn> turns, Lookup look) {
        List<Turn> rows = new ArrayList<>();
        Map<String, List<UsageRecord>> agents = new LinkedHashMap<>();
        Map<String, List<UsageRecord>> tasks = new LinkedHashMap<>();
        for (Turn t : turns) {
            UsageRecord first = t.first();
            if (!t.task()) {
                if (first.agentId() == null) {
                    rows.add(t);
                    continue;
                }
                agents.computeIfAbsent(first.agentId(), k -> new ArrayList<>()).addAll(t.records());
                continue;
            }
            String id = first.taskId() != null ? first.taskId() : t.key();
            tasks.computeIfAbsent(id, k -> new ArrayList<>()).addAll(t.records());
        }
        agents.forEach((id, records) -> rows.add(new Turn(AGENT_ROW + id, false, records)));
        tasks.forEach((id, records) -> rows.add(new Turn(TASK_ROW + id, true, records)));
        return rows.stream().filter(t -> t.cost() > 0)
                .sorted(Comparator.comparingDouble(Turn::cost).reversed()).limit(TOP)
                .map(t -> spend(t, look, t.key().startsWith(TASK_ROW) || t.key().startsWith(AGENT_ROW))).toList();
    }

    private static final String TASK_ROW = "task:", AGENT_ROW = "agent:";

    private static UsageDtos.Spend spend(Turn t, Lookup look) {
        return spend(t, look, false);
    }

    /** {@code grouped}: several turns of one task added up: it has no single round's step or message to point at. */
    private static UsageDtos.Spend spend(Turn t, Lookup look, boolean grouped) {
        UsageRecord r = t.first();
        List<String> reasons = new ArrayList<>();
        if (t.calls() >= MANY_CALLS) {
            reasons.add("many_calls");
        }
        if (t.context() >= BIG_CONTEXT) {
            reasons.add("big_context");
        }
        if (!t.task() && pricey(t, look)) {
            reasons.add("pricey_simple");
        }
        if (RunMeter.STOPPED.equals(t.outcome()) || RunMeter.ERROR.equals(t.outcome())) {
            reasons.add("stopped");
        }
        return new UsageDtos.Spend(t.key(), t.task() ? "task" : grouped ? "agent" : "reply",
                grouped ? t.records().stream().map(UsageRecord::at).filter(Objects::nonNull)
                        .max(Comparator.naturalOrder()).orElse(r.at()) : r.at(),
                r.user(), look.userName(r.user()),
                r.agentId(), r.agentId() == null ? null : look.agentName(r.agentId()), r.taskId(),
                r.taskId() == null ? null : look.taskTitle(r.taskId()), grouped ? null : r.messageId(),
                grouped ? null : r.step(), t.cost(),
                t.records().stream().mapToLong(UsageRecord::total).sum(),
                t.records().stream().mapToInt(UsageRecord::requests).sum(),
                t.records().stream().mapToInt(UsageRecord::toolCalls).sum(), t.context(),
                t.records().stream().map(UsageRecord::model).filter(Objects::nonNull).distinct().toList(), reasons);
    }

    /** Cache writes cost more than reads: lots of them mean the conversation keeps starting over (a new session, a new model). */
    private static java.util.Optional<UsageDtos.Insight> cacheChurn(List<Turn> replies, double all) {
        long write = 0, read = 0;
        for (Turn t : replies) {
            for (UsageRecord r : t.records()) {
                write += r.cacheWrite();
                read += r.cacheRead();
            }
        }
        if (write < 1_000_000 || write < 0.25 * (write + read)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new UsageDtos.Insight("cache_churn", replies.size(), null,
                (double) write / (write + read), null, null));
    }

    /**
     * Tasks that cost far more than the usual one of their kind: a vague brief, many review rounds, a step that kept
     * failing. A coding task is only compared with coding tasks (they cost more by nature), and a kind needs a few
     * tasks before "usual" means anything.
     */
    private static java.util.Optional<UsageDtos.Insight> costlyTasks(List<UsageRecord> records, double all, Lookup look) {
        Map<String, Double> byTask = new LinkedHashMap<>();
        records.stream().filter(r -> r.taskId() != null && r.costUsd() != null)
                .forEach(r -> byTask.merge(r.taskId(), r.costUsd(), Double::sum));
        Map<String, List<Map.Entry<String, Double>>> byKind = new LinkedHashMap<>();
        byTask.entrySet().forEach(e -> byKind.computeIfAbsent(String.valueOf(look.taskKind(e.getKey())), k -> new ArrayList<>()).add(e));
        List<Map.Entry<String, Double>> costly = new ArrayList<>();
        for (List<Map.Entry<String, Double>> kind : byKind.values()) {
            if (kind.size() < 5) {
                continue;
            }
            List<Double> sorted = kind.stream().map(Map.Entry::getValue).sorted().toList();
            double median = sorted.get(sorted.size() / 2);
            kind.stream().filter(e -> e.getValue() >= 1 && e.getValue() > 3 * median).forEach(costly::add);
        }
        costly.sort(Map.Entry.<String, Double>comparingByValue().reversed());
        if (costly.isEmpty()) {
            return java.util.Optional.empty();
        }
        double usd = costly.stream().mapToDouble(Map.Entry::getValue).sum();
        return java.util.Optional.of(new UsageDtos.Insight("costly_tasks", costly.size(), usd, all == 0 ? 0 : usd / all,
                null, look.taskTitle(costly.get(0).getKey())));
    }

    /**
     * Who (in the company view: people; for one person: agents) spends at least twice what they did the period before,
     * and at least $5 more: the change worth asking about.
     */
    private static java.util.Optional<UsageDtos.Insight> rising(List<UsageRecord> records, List<UsageRecord> previous,
                                                               double all, Lookup look) {
        boolean people = records.stream().map(UsageRecord::user).filter(Objects::nonNull).distinct().count() > 1;
        Function<UsageRecord, String> key = r -> people ? r.user() : r.agentId();
        Map<String, Double> now = costBy(records, key), before = costBy(previous, key);
        List<Map.Entry<String, Double>> up = now.entrySet().stream().filter(e -> e.getKey() != null)
                .filter(e -> e.getValue() - before.getOrDefault(e.getKey(), 0.0) >= 5 && e.getValue() >= 2 * before.getOrDefault(e.getKey(), 0.0))
                .sorted(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue() - before.getOrDefault(e.getKey(), 0.0)).reversed())
                .toList();
        if (up.isEmpty() || previous.isEmpty()) {
            return java.util.Optional.empty();
        }
        double extra = up.stream().mapToDouble(e -> e.getValue() - before.getOrDefault(e.getKey(), 0.0)).sum();
        String first = up.get(0).getKey();
        return java.util.Optional.of(new UsageDtos.Insight(people ? "rising_people" : "rising_agents", up.size(), extra,
                all == 0 ? 0 : extra / all, null, people ? look.userName(first) : look.agentName(first)));
    }

    private static Map<String, Double> costBy(List<UsageRecord> records, Function<UsageRecord, String> key) {
        Map<String, Double> out = new java.util.HashMap<>();
        records.stream().filter(r -> r.costUsd() != null && key.apply(r) != null)
                .forEach(r -> out.merge(key.apply(r), r.costUsd(), Double::sum));
        return out;
    }

    private static void add(List<UsageDtos.Insight> out, String code, List<Turn> turns, double all, Double saving,
                            String detail) {
        if (turns.isEmpty()) {
            return;
        }
        double usd = cost(turns);
        if (usd <= 0) {
            return;
        }
        out.add(new UsageDtos.Insight(code, turns.size(), usd, all == 0 ? 0 : usd / all, saving, detail));
    }

    private static double cost(List<?> items) {
        double usd = 0;
        for (Object o : items) {
            if (o instanceof UsageRecord r && r.costUsd() != null) {
                usd += r.costUsd();
            } else if (o instanceof Turn t) {
                usd += t.cost();
            }
        }
        return usd;
    }

    /** Totals per key, the dearest first. */
    private static List<UsageDtos.Total> group(List<UsageRecord> records, Function<UsageRecord, String> key,
                                               Function<String, String> label) {
        Map<String, List<UsageRecord>> by = new LinkedHashMap<>();
        records.forEach(r -> by.computeIfAbsent(String.valueOf(key.apply(r)), k -> new ArrayList<>()).add(r));
        List<UsageDtos.Total> out = new ArrayList<>();
        by.forEach((k, list) -> out.add(TokenUsageService.sumOf(k, label.apply(k), list)));
        out.sort(Comparator.comparing((UsageDtos.Total t) -> t.costUsd() == null ? 0 : t.costUsd()).reversed()
                .thenComparing(Comparator.comparingLong(UsageDtos.Total::total).reversed()));
        return out;
    }
}
