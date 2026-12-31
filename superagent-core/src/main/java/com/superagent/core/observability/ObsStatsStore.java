package com.superagent.core.observability;

import java.time.Instant;
import java.util.List;

/**
 * Aggregates over the observability detail, computed in the database: the pages and the alerts never read raw rows
 * into memory, so a busy company's month adds up as exactly as a quiet one's week. Scoped to the current company.
 * Percentiles are exact (nearest rank).
 */
public interface ObsStatsStore {

    enum Dimension { USER, PROJECT, AGENT, MODEL, STEP }

    record TraceTotals(int traces, int done, int failed, int running, long p95Ms) {
    }

    record CallTotals(int calls, double costUsd, long tokensIn, long tokensOut) {
    }

    record ModelRow(String model, String provider, int calls, double costUsd, long tokensIn, long tokensOut,
                    long tokensCacheRead, long tokensCacheWrite, int errors, long avgMs, long p95Ms) {
    }

    /** One slice of runs; for {@link Dimension#MODEL} the latency is that model's calls', for STEP its turns'. */
    record GroupRow(String key, int traces, int done, int failed, double costUsd, long p95Ms) {
    }

    /** {@code flow} and {@code model} are null when grouped by type only. */
    record QualityRow(String flow, String model, String type, int count, double sum) {
    }

    record CostSplit(double failedRunUsd, double errorCallUsd, int successes, double successCostUsd,
                     double medianTaskUsd) {
    }

    record TaskCost(String traceId, String title, double costUsd) {
    }

    /** Model cost by what it ran for: a run's kind ({@code TASK}, {@code CHAT}…) or {@code OTHER} when it has no trace. */
    record PoolRow(String pool, int calls, double costUsd) {
    }

    record Latency(int count, long p50Ms, long p95Ms, long p99Ms) {
    }

    TraceTotals traces(Instant from, Instant to, String userId);

    CallTotals calls(Instant from, Instant to, String userId);

    List<ModelRow> models(Instant from, Instant to);

    /** The {@code limit} slices with the highest cost (then most runs). */
    List<GroupRow> groups(Instant from, Instant to, Dimension dimension, int limit);

    /** Runs by kind of work and how the model was chosen ({@code routing} null when it was not recorded). */
    record FlowRoutingRow(String flow, String routing, int traces, int done, int failed, double costUsd, long p95Ms) {
    }

    /** Runs that went to a Worker and how long they spent there; the spans are sampled, so the time is scaled. */
    record WorkerTime(int runs, int spans, long ms) {
    }

    /** Calls to services outside the platform: MCP tools and outbound HTTP; sampled spans scaled back up. */
    record ExternalCalls(int mcp, int http) {
        public int total() {
            return mcp + http;
        }
    }

    List<FlowRoutingRow> flowRouting(Instant from, Instant to);

    /** One kind of work's runs over the range: the numbers a default is calibrated against. */
    record FlowBaselineRow(String flow, int traces, int done, int failed, int escalated, double costUsd, long p95Ms,
                           double p95TaskCostUsd) {
    }

    List<FlowBaselineRow> flowBaseline(Instant from, Instant to);

    /** One model's task runs in one kind of work: the task count, how they ended, and what their calls cost. */
    record FlowModelRow(String flow, String model, int traces, int done, int failed, double costUsd) {
    }

    /** Each model's task outcomes per kind of work, dearest first. */
    List<FlowModelRow> flowModels(Instant from, Instant to);

    WorkerTime workerTime(Instant from, Instant to);

    ExternalCalls externalCalls(Instant from, Instant to);

    List<QualityRow> quality(Instant from, Instant to, boolean byWork);

    CostSplit costSplit(Instant from, Instant to);

    /** Model cost per pool, dearest first. */
    List<PoolRow> pools(Instant from, Instant to);

    /** What the prompt cache did per model: read, written, and the plain input beside it; {@code reuseRate} = read/(in+read). */
    record CacheRow(String model, int calls, long input, long cacheRead, long cacheWrite, double reuseRate) {
    }

    List<CacheRow> cacheStats(Instant from, Instant to);

    /** Tasks costing at least {@code atLeast}, dearest first. */
    List<TaskCost> costlyTasks(Instant from, Instant to, double atLeast, int limit);

    /** Durations of the traces that ended in the range. */
    Latency latency(Instant from, Instant to);
}
