package com.superagent.storage.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.observability.ObsStatsStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The observability aggregates as SQL over the detail tables. A percentile is
 * the nearest-rank value: count the rows, then read the one at that rank with LIMIT/OFFSET.
 */
public class PgObsStatsStore implements ObsStatsStore {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String STEP_KEY = "CASE WHEN step IS NULL OR step = '' THEN name ELSE step END";
    private static final String OK = "SUM(CASE WHEN %s = 'OK' THEN 1 ELSE 0 END)";
    private static final String ERR = "SUM(CASE WHEN %s = 'ERROR' THEN 1 ELSE 0 END)";
    private static final String ESCALATED = "SUM(CASE WHEN t.routing = 'escalation' THEN 1 ELSE 0 END)";

    private final JdbcTemplate jdbc;

    public PgObsStatsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public TraceTotals traces(Instant from, Instant to, String userId) {
        Where w = new Where("obs_trace", "started_at", from, to);
        if (userId != null) {
            w.and("user_id = ?", userId);
        }
        // The percentile is a second query: run it after this one's connection is back, never inside its mapper.
        int[] counts = jdbc.queryForObject("SELECT COUNT(*), " + OK.formatted("status") + ", " + ERR.formatted("status")
                        + ", SUM(CASE WHEN status = 'RUNNING' THEN 1 ELSE 0 END) " + w.sql(),
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)}, w.args());
        int[] c = counts == null ? new int[4] : counts;
        return new TraceTotals(c[0], c[1], c[2], c[3], percentile("duration_ms", w, 0.95));
    }

    @Override
    public CallTotals calls(Instant from, Instant to, String userId) {
        Where w = new Where("obs_model_call", "created_at", from, to);
        if (userId != null) {
            w.and("trace_id IN (SELECT id FROM obs_trace WHERE company_id = ? AND user_id = ?)",
                    TenantSchema.company(), userId);
        }
        return jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(cost_usd), 0), COALESCE(SUM(tokens_in), 0), "
                        + "COALESCE(SUM(tokens_out), 0) " + w.sql(),
                (rs, i) -> new CallTotals(rs.getInt(1), rs.getDouble(2), rs.getLong(3), rs.getLong(4)), w.args());
    }

    @Override
    public List<ModelRow> models(Instant from, Instant to) {
        Where w = new Where("obs_model_call", "created_at", from, to);
        List<ModelRow> rows = jdbc.query("SELECT model, provider, COUNT(*), COALESCE(SUM(cost_usd), 0), "
                        + "COALESCE(SUM(tokens_in), 0), COALESCE(SUM(tokens_out), 0), COALESCE(SUM(tokens_cache_read), 0), "
                        + "COALESCE(SUM(tokens_cache_write), 0), " + ERR.formatted("status") + ", COALESCE(AVG(total_ms), 0) "
                        + w.sql() + " GROUP BY model, provider ORDER BY COALESCE(SUM(cost_usd), 0) DESC LIMIT 200",
                (rs, i) -> new ModelRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getDouble(4), rs.getLong(5),
                        rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getInt(9), Math.round(rs.getDouble(10)), 0),
                w.args());
        // The percentile is a second query per model: run them after the list is back, not inside its mapper.
        List<ModelRow> out = new ArrayList<>();
        for (ModelRow r : rows) {
            Where one = new Where("obs_model_call", "created_at", from, to).and("model = ?", r.model())
                    .and("provider = ?", r.provider());
            out.add(new ModelRow(r.model(), r.provider(), r.calls(), r.costUsd(), r.tokensIn(), r.tokensOut(),
                    r.tokensCacheRead(), r.tokensCacheWrite(), r.errors(), r.avgMs(), percentile("total_ms", one, 0.95)));
        }
        return out;
    }

    @Override
    public List<GroupRow> groups(Instant from, Instant to, Dimension dimension, int limit) {
        return switch (dimension) {
            case USER -> byTraceColumn("user_id", from, to, limit);
            case PROJECT -> byTraceColumn("project_id", from, to, limit);
            case AGENT -> byTraceColumn("agent_id", from, to, limit);
            case MODEL -> byModel(from, to, limit);
            case STEP -> bySteps(from, to, limit);
        };
    }

    @Override
    public List<FlowRoutingRow> flowRouting(Instant from, Instant to) {
        String company = TenantSchema.company();
        List<FlowRoutingRow> rows = jdbc.query("SELECT COALESCE(t.flow, '') flow, COALESCE(t.routing, '') routing, "
                        + "COUNT(*), " + OK.formatted("t.status") + ", " + ERR.formatted("t.status")
                        + ", COALESCE(SUM(c.cost), 0) FROM obs_trace t LEFT JOIN "
                        + "(SELECT trace_id, SUM(cost_usd) cost FROM obs_model_call WHERE company_id = ? AND created_at >= ? "
                        + "AND created_at <= ? GROUP BY trace_id) c ON c.trace_id = t.id "
                        + "WHERE t.company_id = ? AND t.started_at >= ? AND t.started_at <= ? AND COALESCE(t.flow, '') <> '' "
                        + "GROUP BY COALESCE(t.flow, ''), COALESCE(t.routing, '') "
                        + "ORDER BY COALESCE(SUM(c.cost), 0) DESC LIMIT 100",
                (rs, i) -> new FlowRoutingRow(blank(rs.getString("flow")), blank(rs.getString("routing")),
                        rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getDouble(6), 0),
                company, PgTime.ts(from), PgTime.ts(to), company, PgTime.ts(from), PgTime.ts(to));
        List<FlowRoutingRow> out = new ArrayList<>();
        for (FlowRoutingRow r : rows) {
            Where one = new Where("obs_trace", "started_at", from, to)
                    .and("COALESCE(flow, '') = ?", r.flow() == null ? "" : r.flow())
                    .and("COALESCE(routing, '') = ?", r.routing() == null ? "" : r.routing());
            out.add(new FlowRoutingRow(r.flow(), r.routing(), r.traces(), r.done(), r.failed(), r.costUsd(),
                    percentile("duration_ms", one, 0.95)));
        }
        return out;
    }

    @Override
    public List<PoolRow> pools(Instant from, Instant to) {
        return jdbc.query("SELECT COALESCE(t.kind, 'OTHER'), COUNT(*), COALESCE(SUM(c.cost_usd), 0) "
                        + "FROM obs_model_call c LEFT JOIN obs_trace t ON t.company_id = c.company_id AND t.id = c.trace_id "
                        + "WHERE c.company_id = ? AND c.created_at >= ? AND c.created_at <= ? "
                        + "GROUP BY COALESCE(t.kind, 'OTHER') ORDER BY COALESCE(SUM(c.cost_usd), 0) DESC, COUNT(*) DESC",
                (rs, i) -> new PoolRow(blank(rs.getString(1)), rs.getInt(2), rs.getDouble(3)),
                TenantSchema.company(), PgTime.ts(from), PgTime.ts(to));
    }

    @Override
    public List<FlowBaselineRow> flowBaseline(Instant from, Instant to) {
        String company = TenantSchema.company();
        List<FlowBaselineRow> rows = jdbc.query("SELECT COALESCE(t.flow, '') flow, COUNT(*), " + OK.formatted("t.status")
                        + ", " + ERR.formatted("t.status") + ", " + ESCALATED + ", COALESCE(SUM(c.cost), 0) "
                        + "FROM obs_trace t LEFT JOIN "
                        + "(SELECT trace_id, SUM(cost_usd) cost FROM obs_model_call WHERE company_id = ? AND created_at >= ? "
                        + "AND created_at <= ? GROUP BY trace_id) c ON c.trace_id = t.id "
                        + "WHERE t.company_id = ? AND t.started_at >= ? AND t.started_at <= ? AND t.kind = 'TASK' "
                        + "AND COALESCE(t.flow, '') <> '' "
                        + "GROUP BY COALESCE(t.flow, '') ORDER BY COUNT(*) DESC LIMIT 100",
                (rs, i) -> new FlowBaselineRow(blank(rs.getString("flow")), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getDouble(6), 0, 0),
                company, PgTime.ts(from), PgTime.ts(to), company, PgTime.ts(from), PgTime.ts(to));
        List<FlowBaselineRow> out = new ArrayList<>();
        for (FlowBaselineRow r : rows) {
            Where one = new Where("obs_trace", "started_at", from, to).and("kind = ?", "TASK")
                    .and("COALESCE(flow, '') = ?", r.flow() == null ? "" : r.flow());
            out.add(new FlowBaselineRow(r.flow(), r.traces(), r.done(), r.failed(), r.escalated(), r.costUsd(),
                    percentile("duration_ms", one, 0.95),
                    percentileTaskCost(r.flow() == null ? "" : r.flow(), from, to, 0.95)));
        }
        return out;
    }

    @Override
    public List<FlowModelRow> flowModels(Instant from, Instant to) {
        String company = TenantSchema.company();
        return jdbc.query("SELECT COALESCE(t.flow, '') flow, COALESCE(t.model, '') model, COUNT(*), "
                        + OK.formatted("t.status") + ", " + ERR.formatted("t.status") + ", COALESCE(SUM(c.cost), 0) "
                        + "FROM obs_trace t LEFT JOIN "
                        + "(SELECT trace_id, SUM(cost_usd) cost FROM obs_model_call WHERE company_id = ? AND created_at >= ? "
                        + "AND created_at <= ? GROUP BY trace_id) c ON c.trace_id = t.id "
                        + "WHERE t.company_id = ? AND t.started_at >= ? AND t.started_at <= ? AND t.kind = 'TASK' "
                        + "AND COALESCE(t.flow, '') <> '' AND COALESCE(t.model, '') <> '' "
                        + "GROUP BY COALESCE(t.flow, ''), COALESCE(t.model, '') "
                        + "ORDER BY COALESCE(SUM(c.cost), 0) DESC, COUNT(*) DESC LIMIT 200",
                (rs, i) -> new FlowModelRow(blank(rs.getString(1)), blank(rs.getString(2)), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getDouble(6)),
                company, PgTime.ts(from), PgTime.ts(to), company, PgTime.ts(from), PgTime.ts(to));
    }

    /** The 95th percentile of a task's own cost (the ledger summed per trace), not of its calls. */
    private double percentileTaskCost(String flow, Instant from, Instant to, double p) {
        String company = TenantSchema.company();
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM obs_trace WHERE company_id = ? AND started_at >= ? "
                        + "AND started_at <= ? AND kind = 'TASK' AND COALESCE(flow, '') = ?",
                Integer.class, company, PgTime.ts(from), PgTime.ts(to), flow);
        if (n == null || n == 0) {
            return 0;
        }
        int offset = Math.max(0, Math.min(n - 1, (int) Math.ceil(n * p) - 1));
        Double v = jdbc.queryForObject("SELECT c FROM (SELECT t.id, COALESCE(SUM(m.cost_usd), 0) c FROM obs_trace t "
                        + "LEFT JOIN obs_model_call m ON m.company_id = t.company_id AND m.trace_id = t.id "
                        + "AND m.created_at >= ? AND m.created_at <= ? WHERE t.company_id = ? AND t.started_at >= ? "
                        + "AND t.started_at <= ? AND t.kind = 'TASK' AND COALESCE(t.flow, '') = ? GROUP BY t.id) x "
                        + "ORDER BY c LIMIT 1 OFFSET ?",
                Double.class, PgTime.ts(from), PgTime.ts(to), company, PgTime.ts(from), PgTime.ts(to), flow, offset);
        return v == null ? 0 : v;
    }

    @Override
    public List<CacheRow> cacheStats(Instant from, Instant to) {
        Where w = new Where("obs_model_call", "created_at", from, to);
        List<CacheRow> rows = jdbc.query("SELECT COALESCE(model, ''), COUNT(*), COALESCE(SUM(tokens_in), 0), "
                        + "COALESCE(SUM(tokens_cache_read), 0), COALESCE(SUM(tokens_cache_write), 0) " + w.sql()
                        + " GROUP BY COALESCE(model, '') ORDER BY COALESCE(SUM(cost_usd), 0) DESC, COUNT(*) DESC LIMIT 50",
                (rs, i) -> new CacheRow(blank(rs.getString(1)), rs.getInt(2), rs.getLong(3), rs.getLong(4),
                        rs.getLong(5), 0), w.args());
        List<CacheRow> out = new ArrayList<>();
        for (CacheRow r : rows) {
            long seen = r.input() + r.cacheRead();
            out.add(new CacheRow(r.model(), r.calls(), r.input(), r.cacheRead(), r.cacheWrite(),
                    seen == 0 ? 0 : (double) r.cacheRead() / seen));
        }
        return out;
    }

    @Override
    public WorkerTime workerTime(Instant from, Instant to) {
        Where w = new Where("obs_span", "started_at", from, to).and("kind = ?", "WORKER");
        return jdbc.queryForObject("SELECT COUNT(DISTINCT trace_id), COUNT(*), "
                        + "COALESCE(SUM(duration_ms * sample_rate), 0) " + w.sql(),
                (rs, i) -> new WorkerTime(rs.getInt(1), rs.getInt(2), (long) rs.getDouble(3)), w.args());
    }

    @Override
    public ExternalCalls externalCalls(Instant from, Instant to) {
        Where w = new Where("obs_span", "started_at", from, to).and("kind IN (?, ?)", "MCP", "HTTP");
        return jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN kind = 'MCP' THEN sample_rate ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN kind = 'HTTP' THEN sample_rate ELSE 0 END), 0) " + w.sql(),
                (rs, i) -> new ExternalCalls((int) Math.round(rs.getDouble(1)), (int) Math.round(rs.getDouble(2))),
                w.args());
    }

    private List<GroupRow> byTraceColumn(String column, Instant from, Instant to, int limit) {
        String key = "COALESCE(t." + column + ", '')";
        String company = TenantSchema.company();
        List<GroupRow> rows = jdbc.query("SELECT " + key + ", COUNT(*), " + OK.formatted("t.status") + ", "
                        + ERR.formatted("t.status") + ", COALESCE(SUM(c.cost), 0) FROM obs_trace t LEFT JOIN "
                        + "(SELECT trace_id, SUM(cost_usd) cost FROM obs_model_call WHERE company_id = ? AND created_at >= ? "
                        + "AND created_at <= ? GROUP BY trace_id) c ON c.trace_id = t.id "
                        + "WHERE t.company_id = ? AND t.started_at >= ? AND t.started_at <= ? GROUP BY " + key
                        + " ORDER BY COALESCE(SUM(c.cost), 0) DESC, COUNT(*) DESC LIMIT ?",
                (rs, i) -> new GroupRow(blank(rs.getString(1)), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getDouble(5), 0),
                company, PgTime.ts(from), PgTime.ts(to), company, PgTime.ts(from), PgTime.ts(to), limit);
        List<GroupRow> out = new ArrayList<>();
        for (GroupRow r : rows) {
            Where one = new Where("obs_trace", "started_at", from, to)
                    .and("COALESCE(" + column + ", '') = ?", r.key() == null ? "" : r.key());
            out.add(new GroupRow(r.key(), r.traces(), r.done(), r.failed(), r.costUsd(), percentile("duration_ms", one, 0.95)));
        }
        return out;
    }

    private List<GroupRow> byModel(Instant from, Instant to, int limit) {
        List<GroupRow> rows = jdbc.query("SELECT c.model, COUNT(DISTINCT c.trace_id), "
                        + "COUNT(DISTINCT CASE WHEN t.status = 'OK' THEN c.trace_id END), "
                        + "COUNT(DISTINCT CASE WHEN t.status = 'ERROR' THEN c.trace_id END), COALESCE(SUM(c.cost_usd), 0) "
                        + "FROM obs_model_call c LEFT JOIN obs_trace t ON t.company_id = c.company_id AND t.id = c.trace_id "
                        + "WHERE c.company_id = ? AND c.created_at >= ? AND c.created_at <= ? GROUP BY c.model "
                        + "ORDER BY COALESCE(SUM(c.cost_usd), 0) DESC LIMIT ?",
                (rs, i) -> new GroupRow(blank(rs.getString(1)), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getDouble(5), 0),
                TenantSchema.company(), PgTime.ts(from), PgTime.ts(to), limit);
        List<GroupRow> out = new ArrayList<>();
        for (GroupRow r : rows) {
            Where one = new Where("obs_model_call", "created_at", from, to).and("model = ?", r.key() == null ? "" : r.key());
            out.add(new GroupRow(r.key(), r.traces(), r.done(), r.failed(), r.costUsd(), percentile("total_ms", one, 0.95)));
        }
        return out;
    }

    private List<GroupRow> bySteps(Instant from, Instant to, int limit) {
        Where w = new Where("obs_span", "started_at", from, to).and("kind = ?", "MODEL");
        List<GroupRow> rows = jdbc.query("SELECT " + STEP_KEY + ", COUNT(*), " + OK.formatted("status") + ", "
                        + ERR.formatted("status") + ", COALESCE(SUM(cost_usd), 0) " + w.sql() + " GROUP BY " + STEP_KEY
                        + " ORDER BY COUNT(*) DESC LIMIT " + Math.max(1, limit),
                (rs, i) -> new GroupRow(blank(rs.getString(1)), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getDouble(5), 0), w.args());
        List<GroupRow> out = new ArrayList<>();
        for (GroupRow r : rows) {
            Where one = new Where("obs_span", "started_at", from, to).and("kind = ?", "MODEL")
                    .and(STEP_KEY + " = ?", r.key() == null ? "" : r.key());
            out.add(new GroupRow(r.key(), r.traces(), r.done(), r.failed(), r.costUsd(), percentile("duration_ms", one, 0.95)));
        }
        out.sort((a, b) -> Long.compare(b.p95Ms(), a.p95Ms()));
        return out;
    }

    @Override
    public List<QualityRow> quality(Instant from, Instant to, boolean byWork) {
        if (!byWork) {
            Where w = new Where("obs_quality_signal", "created_at", from, to);
            return jdbc.query("SELECT type, COUNT(*), COALESCE(SUM(signal_value), 0) " + w.sql() + " GROUP BY type ORDER BY type",
                    (rs, i) -> new QualityRow(null, null, rs.getString(1), rs.getInt(2), rs.getDouble(3)), w.args());
        }
        String flow = "COALESCE(t.flow, '')";
        String model = "COALESCE(t.model, '')";
        return jdbc.query("SELECT " + flow + ", " + model + ", q.type, COUNT(*), COALESCE(SUM(q.signal_value), 0) "
                        + "FROM obs_quality_signal q LEFT JOIN obs_trace t ON t.company_id = q.company_id AND t.id = q.trace_id "
                        + "WHERE q.company_id = ? AND q.created_at >= ? AND q.created_at <= ? "
                        + "GROUP BY " + flow + ", " + model + ", q.type ORDER BY " + flow + ", " + model + ", q.type",
                (rs, i) -> new QualityRow(blank(rs.getString(1)), blank(rs.getString(2)), rs.getString(3), rs.getInt(4),
                        rs.getDouble(5)),
                TenantSchema.company(), PgTime.ts(from), PgTime.ts(to));
    }

    @Override
    public CostSplit costSplit(Instant from, Instant to) {
        String company = TenantSchema.company();
        String join = " FROM obs_model_call c LEFT JOIN obs_trace t ON t.company_id = c.company_id AND t.id = c.trace_id "
                + "WHERE c.company_id = ? AND c.created_at >= ? AND c.created_at <= ? ";
        double failedRuns = sum("SELECT COALESCE(SUM(c.cost_usd), 0)" + join + "AND t.status IN ('ERROR', 'CANCELLED')",
                company, PgTime.ts(from), PgTime.ts(to));
        // An errored call in a run that still succeeded is waste too; in a failed run it is already counted above.
        double errorCalls = sum("SELECT COALESCE(SUM(c.cost_usd), 0)" + join + "AND c.status = 'ERROR' "
                + "AND (t.status IS NULL OR t.status NOT IN ('ERROR', 'CANCELLED'))", company, PgTime.ts(from), PgTime.ts(to));
        Integer successes = jdbc.queryForObject("SELECT COUNT(*) FROM obs_trace WHERE company_id = ? AND started_at >= ? "
                + "AND started_at <= ? AND kind = 'TASK' AND status = 'OK'", Integer.class, company, PgTime.ts(from), PgTime.ts(to));
        double successCost = sum("SELECT COALESCE(SUM(c.cost_usd), 0)" + join + "AND t.kind = 'TASK' AND t.status = 'OK'",
                company, PgTime.ts(from), PgTime.ts(to));
        return new CostSplit(failedRuns, errorCalls, successes == null ? 0 : successes, successCost, medianTaskCost(from, to));
    }

    @Override
    public List<TaskCost> costlyTasks(Instant from, Instant to, double atLeast, int limit) {
        String company = TenantSchema.company();
        return jdbc.query("SELECT x.tid, t.summary, x.cost FROM (" + TASK_COSTS + ") x JOIN obs_trace t "
                        + "ON t.company_id = ? AND t.id = x.tid WHERE x.cost >= ? ORDER BY x.cost DESC LIMIT ?",
                (rs, i) -> new TaskCost(rs.getString(1), title(rs.getString(2), rs.getString(1)), rs.getDouble(3)),
                company, PgTime.ts(from), PgTime.ts(to), company, atLeast, limit);
    }

    @Override
    public Latency latency(Instant from, Instant to) {
        Where w = new Where("obs_trace", "ended_at", from, to).and("duration_ms IS NOT NULL");
        Integer n = jdbc.queryForObject("SELECT COUNT(*) " + w.sql(), Integer.class, w.args());
        return new Latency(n == null ? 0 : n, percentile("duration_ms", w, 0.50), percentile("duration_ms", w, 0.95),
                percentile("duration_ms", w, 0.99));
    }

    /** Each task's model cost in the range: one row per task that made calls. */
    private static final String TASK_COSTS = "SELECT c.trace_id tid, SUM(c.cost_usd) cost FROM obs_model_call c "
            + "JOIN obs_trace t ON t.company_id = c.company_id AND t.id = c.trace_id "
            + "WHERE c.company_id = ? AND c.created_at >= ? AND c.created_at <= ? AND t.kind = 'TASK' GROUP BY c.trace_id";

    private double medianTaskCost(Instant from, Instant to) {
        String company = TenantSchema.company();
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (" + TASK_COSTS + ") x", Integer.class,
                company, PgTime.ts(from), PgTime.ts(to));
        if (n == null || n == 0) {
            return 0;
        }
        List<Double> mid = jdbc.queryForList("SELECT x.cost FROM (" + TASK_COSTS + ") x ORDER BY x.cost LIMIT ? OFFSET ?",
                Double.class, company, PgTime.ts(from), PgTime.ts(to), n % 2 == 1 ? 1 : 2, n % 2 == 1 ? n / 2 : n / 2 - 1);
        return mid.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    /** Nearest-rank percentile of {@code column} over the rows {@code w} selects (nulls skipped); 0 for none. */
    private long percentile(String column, Where w, double p) {
        Where present = w.copy().and(column + " IS NOT NULL");
        Integer n = jdbc.queryForObject("SELECT COUNT(*) " + present.sql(), Integer.class, present.args());
        if (n == null || n == 0) {
            return 0;
        }
        int offset = Math.max(0, Math.min(n - 1, (int) Math.ceil(n * p) - 1));
        List<Object> args = new ArrayList<>(List.of(present.args()));
        args.add(offset);
        Long v = jdbc.queryForObject("SELECT " + column + " " + present.sql() + " ORDER BY " + column + " LIMIT 1 OFFSET ?",
                Long.class, args.toArray());
        return v == null ? 0 : v;
    }

    private double sum(String sql, Object... args) {
        Double v = jdbc.queryForObject(sql, Double.class, args);
        return v == null ? 0 : v;
    }

    private static String title(String summary, String fallback) {
        try {
            JsonNode n = summary == null ? null : JSON.readTree(summary);
            return n != null && n.hasNonNull("title") ? n.get("title").asText() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String blank(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    /** {@code FROM table WHERE company_id = ? AND time in range [AND …]}, with its arguments. */
    private static final class Where {
        private final StringBuilder sql;
        private final List<Object> args = new ArrayList<>();

        Where(String table, String timeColumn, Instant from, Instant to) {
            sql = new StringBuilder("FROM " + table + " WHERE company_id = ? AND " + timeColumn + " >= ? AND "
                    + timeColumn + " <= ?");
            args.add(TenantSchema.company());
            args.add(PgTime.ts(from));
            args.add(PgTime.ts(to));
        }

        private Where(StringBuilder sql, List<Object> args) {
            this.sql = sql;
            this.args.addAll(args);
        }

        Where and(String condition, Object... values) {
            sql.append(" AND ").append(condition);
            args.addAll(List.of(values));
            return this;
        }

        Where copy() {
            return new Where(new StringBuilder(sql), args);
        }

        String sql() {
            return sql.toString();
        }

        Object[] args() {
            return args.toArray();
        }
    }
}
