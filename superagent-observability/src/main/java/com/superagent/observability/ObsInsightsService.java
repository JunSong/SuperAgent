package com.superagent.observability;

import com.superagent.api.observability.ObsBaselineDto;
import com.superagent.api.observability.ObsBreakdownRowDto;
import com.superagent.api.observability.ObsCostInsightsDto;
import com.superagent.api.observability.ObsFlowRoutingDto;
import com.superagent.api.observability.ObsModelResultDto;
import com.superagent.api.observability.ObsQualityBreakdownDto;
import com.superagent.api.observability.ObsRoutingDto;
import com.superagent.api.observability.ObsRoutingRowDto;
import com.superagent.api.observability.ObsTrendRowDto;
import com.superagent.core.observability.CostRollup;
import com.superagent.core.observability.LatencyRollup;
import com.superagent.core.observability.ObsStatsStore;
import com.superagent.core.observability.ObsStatus;
import com.superagent.core.observability.ObsTrace;
import com.superagent.core.observability.ObservabilityStore;
import com.superagent.core.observability.QualityType;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.core.task.TaskModelChoiceStore;
import com.superagent.core.task.TaskStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The overview's drill-downs and the cost, quality, routing and trend views, aggregated in the database. */
@Service
public class ObsInsightsService {

    private static final int MAX_DAYS = 90;
    /** A task costing this many times the median is listed as an anomaly. */
    static final double ANOMALY_TIMES = 3;
    static final int GROUPS = 100;
    /** Routing reads each task's model decisions one by one: at most this many tasks per view. */
    static final int ROUTING_TASKS = 2_000;
    /** A GB is 10^9 bytes here: the unit storage is sold in. */
    static final long BYTES_PER_GB = 1_000_000_000L;
    private static final String NONE = "（无）";

    private final ObservabilityStore store;
    private final ObsStatsStore stats;
    private TaskModelChoiceStore choices; // null in tests: no routing view
    private ObsSettingsService settings; // null in tests: resources stay unpriced
    private com.superagent.core.file.WorkFileStore files; // null in tests: storage unknown

    public ObsInsightsService(ObservabilityStore store, TaskStore tasks, ObsStatsStore stats) {
        this.store = store;
        this.stats = stats;
    }

    @Autowired(required = false)
    void setChoices(TaskModelChoiceStore choices) {
        this.choices = choices;
    }

    @Autowired(required = false)
    void setSettings(ObsSettingsService settings) {
        this.settings = settings;
    }

    @Autowired(required = false)
    void setFiles(com.superagent.core.file.WorkFileStore files) {
        this.files = files;
    }

    /** {@code by}: user | project | agent | model | step; the {@link #GROUPS} costliest slices. */
    public List<ObsBreakdownRowDto> breakdown(Instant from, Instant to, String by) {
        Instant[] w = window(from, to);
        ObsStatsStore.Dimension dim;
        try {
            dim = ObsStatsStore.Dimension.valueOf((by == null ? "user" : by.strip()).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("by 只能是 user / project / agent / model / step");
        }
        return stats.groups(w[0], w[1], dim, GROUPS).stream().map(r -> new ObsBreakdownRowDto(
                r.key() == null ? NONE : r.key(), r.traces(), r.done(), r.failed(), r.costUsd(), r.p95Ms())).toList();
    }

    /** How each kind of work's models were chosen, and how those runs ended: the baseline a routing change is judged on. */
    public List<ObsFlowRoutingDto> flowRouting(Instant from, Instant to) {
        Instant[] w = window(from, to);
        return stats.flowRouting(w[0], w[1]).stream().map(r -> new ObsFlowRoutingDto(
                r.flow() == null ? NONE : r.flow(), r.routing() == null ? NONE : r.routing(), r.traces(), r.done(),
                r.failed(), r.costUsd(), r.p95Ms())).toList();
    }

    /** Each quality signal's rate per kind of work and model (the task's own, as it ran). */
    public List<ObsQualityBreakdownDto> quality(Instant from, Instant to) {
        Instant[] w = window(from, to);
        return stats.quality(w[0], w[1], true).stream().map(r -> new ObsQualityBreakdownDto(
                r.flow() == null ? NONE : r.flow(), r.model() == null ? NONE : r.model(),
                r.type().toLowerCase(Locale.ROOT), r.count(), r.count() == 0 ? 0 : r.sum() / r.count())).toList();
    }

    /**
     * Each model's task results per kind of work: the success rate and what one successful task cost on average.
     * The capability page shows these beside the profile so an admin can see what the company's own work says.
     */
    public List<ObsModelResultDto> modelResults(Instant from, Instant to) {
        Instant[] w = window(from, to);
        return stats.flowModels(w[0], w[1]).stream().map(r -> new ObsModelResultDto(r.model(), r.flow(),
                r.traces(), r.done(), r.failed(), r.traces() == 0 ? 0 : (double) r.done() / r.traces(), r.costUsd(),
                r.done() == 0 ? 0 : r.costUsd() / r.done())).toList();
    }

    public ObsCostInsightsDto costs(Instant from, Instant to) {
        Instant[] w = window(from, to);
        double total = stats.calls(w[0], w[1], null).costUsd();
        ObsStatsStore.CostSplit s = stats.costSplit(w[0], w[1]);
        double median = s.medianTaskUsd();
        List<ObsCostInsightsDto.Anomaly> anomalies = median <= 0 ? List.of()
                : stats.costlyTasks(w[0], w[1], median * ANOMALY_TIMES, 20).stream()
                .map(t -> new ObsCostInsightsDto.Anomaly(t.traceId(), t.title(), t.costUsd(), t.costUsd() / median))
                .toList();
        ObsStatsStore.WorkerTime worker = stats.workerTime(w[0], w[1]);
        List<ObsCostInsightsDto.Pool> pools = stats.pools(w[0], w[1]).stream()
                .map(p -> new ObsCostInsightsDto.Pool(p.pool(), p.calls(), p.costUsd())).toList();
        // The resource pools are priced from what the company measures, at the unit prices it sets: an estimate, not
        // a bill. Unpriced (0) shows the quantity without a number.
        ObsCompanySettings cfg = settings == null ? ObsCompanySettings.defaults() : settings.current();
        long storageBytes = files == null ? 0 : files.storedBytes();
        double storageUsd = storageBytes / (double) BYTES_PER_GB * cfg.costStorageGbMonthUsd();
        ObsStatsStore.ExternalCalls external = stats.externalCalls(w[0], w[1]);
        double externalUsd = external.total() * cfg.costExternalCallUsd();
        return new ObsCostInsightsDto(total, s.failedRunUsd() + s.errorCallUsd(), s.failedRunUsd(), s.errorCallUsd(),
                s.successes(), s.successes() == 0 ? 0 : s.successCostUsd() / s.successes(), median,
                worker.runs(), worker.spans(), worker.ms(), pools,
                storageBytes, storageUsd, external.mcp(), external.http(), externalUsd, anomalies);
    }

    /** What the prompt cache read and wrote per model in the range: the case for a longer TTL, or for a steadier prefix. */
    public List<com.superagent.api.observability.ObsCacheRowDto> cache(Instant from, Instant to) {
        Instant[] w = window(from, to);
        return stats.cacheStats(w[0], w[1]).stream()
                .map(c -> new com.superagent.api.observability.ObsCacheRowDto(c.model(), c.calls(), c.input(),
                        c.cacheRead(), c.cacheWrite(), c.reuseRate()))
                .toList();
    }

    /**
     * The baseline each default is calibrated against, per kind of work, and what the numbers suggest. It only
     * describes and advises: no threshold, tier or budget is changed here.
     */
    public ObsBaselineDto baseline(Instant from, Instant to) {
        Instant[] w = window(from, to);
        List<ObsStatsStore.FlowBaselineRow> flows = stats.flowBaseline(w[0], w[1]);
        Map<String, int[]> quality = new HashMap<>(); // flow -> [rework, human, success]
        for (ObsStatsStore.QualityRow q : stats.quality(w[0], w[1], true)) {
            int[] n = quality.computeIfAbsent(q.flow() == null ? "" : q.flow(), k -> new int[3]);
            if (QualityType.REWORK.name().equals(q.type())) {
                n[0] += q.count();
            } else if (QualityType.HUMAN_INTERVENTION.name().equals(q.type())) {
                n[1] += q.count();
            } else if (QualityType.SUCCESS.name().equals(q.type())) {
                n[2] += q.count();
            }
        }
        Map<String, List<Integer>> roundsByFlow = reviewRounds(w[0], w[1]);
        double medianPerSuccess = median(flows.stream().filter(f -> f.done() > 0)
                .map(f -> f.costUsd() / f.done()).toList());
        List<ObsBaselineDto.Row> rows = new ArrayList<>();
        for (ObsStatsStore.FlowBaselineRow f : flows) {
            int[] q = quality.getOrDefault(f.flow() == null ? "" : f.flow(), new int[3]);
            double success = f.traces() == 0 ? 0 : (double) f.done() / f.traces();
            double perSuccess = f.done() == 0 ? 0 : f.costUsd() / f.done();
            double escalated = f.traces() == 0 ? 0 : (double) f.escalated() / f.traces();
            double rework = f.traces() == 0 ? 0 : (double) q[0] / f.traces();
            double human = f.traces() == 0 ? 0 : (double) q[1] / f.traces();
            List<Integer> rounds = roundsByFlow.getOrDefault(f.flow() == null ? "" : f.flow(), List.of());
            int reviewP95 = percentileInt(rounds, 0.95);
            List<String> advice = advice(f, success, perSuccess, escalated, rework, medianPerSuccess, reviewP95);
            double failedShare = f.traces() == 0 ? 0 : (double) f.failed() / f.traces();
            rows.add(new ObsBaselineDto.Row(f.flow(), f.traces(), f.done(), f.failed(), success, f.costUsd(),
                    perSuccess, escalated, rework, human, f.p95Ms(), reviewP95, advice,
                    suggestedTier(escalated, failedShare, perSuccess, medianPerSuccess),
                    reviewP95 == 0 ? 0 : Math.max(3, Math.min(40, reviewP95 + 2)),
                    suggestedCap(f.p95TaskCostUsd())));
        }
        rows.sort(Comparator.comparingDouble(ObsBaselineDto.Row::costUsd).reversed());
        List<Integer> all = roundsByFlow.values().stream().flatMap(List::stream).toList();
        int tasks = all.size();
        int p95 = percentileInt(all, 0.95);
        return new ObsBaselineDto(rows, new ObsBaselineDto.Review(tasks, median(all.stream().map(i -> (double) i)
                .toList()), p95, tasks == 0 ? 0 : Math.max(3, Math.min(40, p95 + 2))));
    }

    /**
     * Which tier this kind of work should start at, from how often it had to climb: a lot of climbing or failing
     * means starting one tier higher; none of either while costing far more than the rest means starting lower. Null
     * leaves the default alone.
     */
    private static String suggestedTier(double escalated, double failedShare, double perSuccess,
                                        double medianPerSuccess) {
        if (escalated >= 0.30 || failedShare >= 0.20) {
            return "advanced";
        }
        if (escalated <= 0.05 && medianPerSuccess > 0 && perSuccess >= medianPerSuccess * 1.5) {
            return "basic";
        }
        return null;
    }

    /** Twice the p95 task cost, rounded up to the next $10: a task over it is worth stopping to ask about. */
    private static double suggestedCap(double p95TaskCostUsd) {
        return p95TaskCostUsd <= 0 ? 0 : Math.ceil(p95TaskCostUsd * 2 / 10) * 10;
    }

    /** What the numbers say about a default, as codes the page translates; never a setting change. */
    private static List<String> advice(ObsStatsStore.FlowBaselineRow f, double success, double perSuccess,
                                       double escalated, double rework, double medianPerSuccess, int reviewP95) {
        List<String> out = new ArrayList<>();
        if (escalated >= 0.3) {
            out.add("ESCALATION_HIGH");
        }
        if (f.traces() > 0 && (double) f.failed() / f.traces() >= 0.2) {
            out.add("FAILURE_HIGH");
        }
        if (rework >= 0.3) {
            out.add("REWORK_HIGH");
        }
        if (medianPerSuccess > 0 && perSuccess >= medianPerSuccess * 1.5) {
            out.add("COST_HIGH");
        }
        if (reviewP95 >= 8) {
            out.add("REVIEW_ROUNDS_HIGH");
        } else if (reviewP95 <= 1 && rework >= 0.2) {
            out.add("REVIEW_THIN");
        }
        return out;
    }

    /**
     * The reviewer's model choices per task, which is how often a task went round its review loop. Only the newest
     * {@link #ROUTING_TASKS} tasks are read, like the routing view.
     */
    private Map<String, List<Integer>> reviewRounds(Instant from, Instant to) {
        Map<String, List<Integer>> out = new LinkedHashMap<>();
        if (choices == null) {
            return out;
        }
        List<ObsTrace> traces = store.traces(from, to, null, null, ROUTING_TASKS).stream()
                .filter(t -> "TASK".equals(t.kind())).toList();
        for (ObsTrace t : traces) {
            List<TaskModelChoice> list = choices.list(t.subjectId());
            if (list.isEmpty()) {
                continue;
            }
            int rounds = (int) list.stream().filter(c -> TaskModelChoice.BY_REVIEWER.equals(c.by())).count();
            String flow = t.summary() == null ? "" : String.valueOf(t.summary().getOrDefault("flow", ""));
            out.computeIfAbsent(flow, k -> new ArrayList<>()).add(rounds);
        }
        return out;
    }

    private static int percentileInt(List<Integer> values, double p) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Integer> sorted = new ArrayList<>(values);
        sorted.sort(Integer::compareTo);
        int rank = (int) Math.ceil(p * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /** How the range's tasks got their models, and how runs on each choice ended. */
    public ObsRoutingDto routing(Instant from, Instant to) {        if (choices == null) {
            return new ObsRoutingDto(List.of(), 0, false);
        }
        Instant[] w = window(from, to);
        List<ObsTrace> traces = store.traces(w[0], w[1], null, null, ROUTING_TASKS + 1).stream()
                .filter(t -> "TASK".equals(t.kind())).toList();
        boolean truncated = traces.size() > ROUTING_TASKS;
        List<ObsTrace> read = truncated ? traces.subList(0, ROUTING_TASKS) : traces;
        Map<List<String>, int[]> groups = new LinkedHashMap<>();
        for (ObsTrace t : read) {
            List<TaskModelChoice> list = choices.list(t.subjectId());
            if (list.isEmpty()) {
                continue;
            }
            TaskModelChoice last = list.stream().filter(c -> !TaskModelChoice.BY_REVIEWER.equals(c.by()))
                    .reduce((a, b) -> b).orElse(list.get(list.size() - 1));
            int[] n = groups.computeIfAbsent(List.of(blank(last.by()), blank(last.model()), blank(last.tier())),
                    k -> new int[3]);
            n[0]++;
            if (t.status() == ObsStatus.OK) n[1]++;
            if (t.status() == ObsStatus.ERROR) n[2]++;
        }
        List<ObsRoutingRowDto> rows = new ArrayList<>();
        groups.forEach((k, n) -> rows.add(new ObsRoutingRowDto(k.get(0), k.get(1), k.get(2), n[0], n[1], n[2])));
        rows.sort(Comparator.comparingInt(ObsRoutingRowDto::count).reversed());
        return new ObsRoutingDto(rows, read.size(), truncated);
    }

    /** Daily cost and p95 from the rollups: up to their retention (13 months by default), not the detail's. */
    public List<ObsTrendRowDto> trend(int days) {
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofDays(Math.max(1, Math.min(days, 400))));
        Map<Instant, double[]> cost = new java.util.TreeMap<>();
        for (CostRollup r : store.costRollups("DAY", from, to, 20_000)) {
            double[] v = cost.computeIfAbsent(r.bucketStart().truncatedTo(ChronoUnit.DAYS), k -> new double[2]);
            v[0] += r.calls();
            v[1] += r.costUsd();
        }
        Map<Instant, LatencyRollup> latency = new HashMap<>();
        store.latencyRollups("DAY", from, to, 1_000).stream().filter(r -> "trace".equals(r.segment()))
                .forEach(r -> latency.put(r.bucketStart().truncatedTo(ChronoUnit.DAYS), r));
        java.util.Set<Instant> daysSeen = new java.util.TreeSet<>(cost.keySet());
        daysSeen.addAll(latency.keySet());
        List<ObsTrendRowDto> rows = new ArrayList<>();
        for (Instant day : daysSeen) {
            double[] c = cost.getOrDefault(day, new double[2]);
            LatencyRollup l = latency.get(day);
            rows.add(new ObsTrendRowDto(day, (int) c[0], c[1], l == null ? 0 : l.count(), l == null ? 0 : l.p95Ms()));
        }
        return rows;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? NONE : s;
    }

    private static Instant[] window(Instant from, Instant to) {
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(Duration.ofDays(7)) : from;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("from must be before to");
        }
        if (Duration.between(start, end).toDays() > MAX_DAYS) {
            start = end.minus(Duration.ofDays(MAX_DAYS));
        }
        return new Instant[] {start, end};
    }
}
