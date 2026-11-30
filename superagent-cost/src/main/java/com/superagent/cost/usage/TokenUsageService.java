package com.superagent.cost.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.usage.UsageDtos;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.gateway.GatewayReportPolicy;
import com.superagent.core.gateway.GatewaySettlementUsage;
import com.superagent.core.usage.TokenUsage;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.core.usage.UsageStore;
import com.superagent.core.user.UserStore;
import com.superagent.cost.ModelPriceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Every model run's tokens, on the person it was for, and what they come to. Tokens are the raw cost and are kept
 * exactly as the CLI counted them; the dollar figure is an estimate from list prices at the time (prices move, relays
 * bill differently), kept with each record so past totals don't shift.
 */
@Service
public class TokenUsageService implements UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(TokenUsageService.class);
    /** Without a listed cache price: what the main vendors charge relative to input (reads ~10%, writes 1.25×, 1h 2×). */
    private static final double CACHE_READ = 0.1;
    /** The background's own checks are booked to this "user" (see ProviderInferenceProbe). */
    private static final String SYSTEM = com.superagent.platform.provider.ProviderInferenceProbe.SYSTEM_USER;
    private static final double CACHE_WRITE = 1.25;
    private static final double CACHE_WRITE_1H = 2.0;

    private final UsageStore store;
    private final ModelPriceService prices;
    private final AgentStore agents;
    private final UserStore users;
    private final ObjectMapper json = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final com.superagent.core.task.TaskStore tasks;
    private com.superagent.core.task.TaskLinkStore links; // null in tests: no subtasks
    private GatewayReportPolicy reportPolicy; // null in tests / no gateway: LEGACY
    private GatewaySettlementUsage gatewaySettlements; // null → cannot serve GATEWAY_PRIMARY
    private com.superagent.core.project.ProjectAccess projects; // null in tests: no project on the records
    private com.superagent.core.project.ProjectStore projectStore; // null in tests: projects show by id
    private com.superagent.platform.provider.ProviderService providers; // null in tests: no model status to keep

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviders(com.superagent.platform.provider.ProviderService providers) {
        this.providers = providers;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLinks(com.superagent.core.task.TaskLinkStore links) {
        this.links = links;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGatewayReport(ObjectProvider<GatewayReportPolicy> policy,
                          ObjectProvider<GatewaySettlementUsage> settlements) {
        this.reportPolicy = policy == null ? null : policy.getIfAvailable();
        this.gatewaySettlements = settlements == null ? null : settlements.getIfAvailable();
    }

    /** Tests wire report mode without Spring. */
    void setGatewayReportForTest(GatewayReportPolicy policy, GatewaySettlementUsage settlements) {
        this.reportPolicy = policy;
        this.gatewaySettlements = settlements;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjectStore(com.superagent.core.project.ProjectStore projectStore) {
        this.projectStore = projectStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(com.superagent.core.project.ProjectAccess projects) {
        this.projects = projects;
    }

    /**
     * Project at record time: task's project first, else the agent's.
     * Lookup failures must not drop the usage row (projects may live on MySQL while usage is on ClickHouse);
     * missing {@link com.superagent.core.tenant.TenantContext} still fails fast.
     */
    private String projectOf(UsageContext context) {
        if (projects == null || context == null) {
            return null;
        }
        try {
            if (context.taskId() != null) {
                var fromTask = projects.projectOfTask(context.taskId());
                if (fromTask.isPresent()) {
                    return fromTask.get();
                }
            }
            if (context.agentId() != null) {
                return projects.projectOfAgent(context.agentId()).orElse(null);
            }
            return null;
        } catch (IllegalStateException e) {
            throw e; // no company context, etc. — do not record under the wrong tenant
        } catch (RuntimeException e) {
            log.warn("project lookup failed while recording {} usage; saving without projectId: {}",
                    context.source(), e.toString());
            return null;
        }
    }

    /** The task a run counts toward: a subtask's runs count toward its complex task. */
    private java.util.function.UnaryOperator<String> rootTask() {
        if (links == null) {
            return id -> id;
        }
        Map<String, String> parent = new java.util.HashMap<>();
        links.all().stream().filter(l -> l.parentId() != null).forEach(l -> parent.put(l.taskId(), l.parentId()));
        return id -> id == null ? null : parent.getOrDefault(id, id);
    }

    public TokenUsageService(UsageStore store, ModelPriceService prices, AgentStore agents, UserStore users,
                             com.superagent.core.task.TaskStore tasks) {
        this.store = store;
        this.prices = prices;
        this.agents = agents;
        this.users = users;
        this.tasks = tasks;
    }

    // --- recording ---

    @Override
    public Double record(UsageContext context, String tokensJson) {
        return record(context, tokensJson, com.superagent.core.usage.RunMeter.Stats.NONE);
    }

    @Override
    public Double record(UsageContext context, String tokensJson, com.superagent.core.usage.RunMeter.Stats stats) {
        List<TokenUsage> used;
        try {
            used = List.of(json.readValue(tokensJson, TokenUsage[].class));
        } catch (Exception e) {
            log.warn("unreadable token usage from a {} run: {}", context.source(), tokensJson);
            return null;
        }
        Instant now = Instant.now();
        Double total = null;
        String project = projectOf(context);
        boolean first = true;
        for (TokenUsage u : used) {
            if (u.nothingUsed()) {
                continue;
            }
            Double usd = cost(u);
            // The run's tools and time go on its first model only, so adding records up counts them once.
            store.save(new UsageRecord(UUID.randomUUID().toString(), now, context.user(), context.source(),
                    context.agentId(), context.taskId(), context.sessionId(), context.cli(), u.model(), u.input(),
                    u.cacheRead(), u.cacheWrite(), u.cacheWrite1h(), u.output(), u.reasoning(), u.contextTokens(), usd,
                    u.cliCostUsd(), context.messageId(), project, context.step(), u.requests(),
                    first ? stats.toolCalls() : 0, first ? stats.durationMs() : 0, stats.outcome(), context.runId()));
            first = false;
            if (usd != null) {
                total = (total == null ? 0 : total) + usd;
            }
            // A real run's answer is the model check, for free (the background's own checks record their result).
            if (providers != null && !SYSTEM.equals(context.user())) {
                providers.answered(context.cli(), u.model());
            }
        }
        return total;
    }

    @Override
    public void recordCost(UsageContext context, String model, double usd) {
        store.save(new UsageRecord(UUID.randomUUID().toString(), Instant.now(), context.user(), context.source(),
                context.agentId(), context.taskId(), context.sessionId(), context.cli(), model, 0, 0, 0, 0, 0, 0, 0, usd,
                null, null, projectOf(context), null, 0, 0, 0, null, context.runId()));
    }

    /** USD by list price; null when the model has none. */
    Double cost(TokenUsage u) {
        Optional<ModelPriceService.Price> found = prices.price(u.model());
        if (found.isEmpty()) {
            return null;
        }
        ModelPriceService.Price p = found.get();
        double read = p.cacheRead() != null ? p.cacheRead() : p.input() * CACHE_READ;
        double write = p.cacheWrite() != null ? p.cacheWrite() : p.input() * CACHE_WRITE;
        long hour = Math.min(u.cacheWrite1h(), u.cacheWrite());
        double usd = u.input() * p.input() + u.cacheRead() * read + (u.cacheWrite() - hour) * write
                + hour * p.input() * CACHE_WRITE_1H + u.output() * p.output();
        return usd / 1_000_000;
    }

    // --- reading ---

    /** What each of these replies of {@code agentId}'s chat cost; replies with no record are left out. */
    public List<UsageDtos.Turn> forReplies(String agentId, java.util.Collection<String> messageIds) {
        Map<String, List<UsageRecord>> byMessage = new java.util.LinkedHashMap<>();
        store.forMessages(messageIds).stream().filter(r -> agentId.equals(r.agentId()))
                .forEach(r -> byMessage.computeIfAbsent(r.messageId(), k -> new ArrayList<>()).add(r));
        List<UsageDtos.Turn> out = new ArrayList<>();
        byMessage.forEach((id, rows) -> {
            boolean partial = rows.stream().anyMatch(r -> r.costUsd() == null && r.total() > 0);
            Double usd = rows.stream().allMatch(r -> r.costUsd() == null) ? null
                    : rows.stream().map(UsageRecord::costUsd).filter(java.util.Objects::nonNull).mapToDouble(Double::doubleValue).sum();
            out.add(new UsageDtos.Turn(id, usd, partial, rows.stream().mapToLong(UsageRecord::total).sum(),
                    rows.stream().mapToLong(UsageRecord::contextTokens).max().orElse(0),
                    rows.stream().mapToInt(UsageRecord::requests).sum(), rows.stream().mapToInt(UsageRecord::toolCalls).sum(),
                    rows.stream().mapToLong(UsageRecord::durationMs).sum(), rows.get(rows.size() - 1).outcome(),
                    rows.stream().map(UsageRecord::model).filter(java.util.Objects::nonNull).distinct().toList()));
        });
        return out;
    }

    public UsageDtos.Task forTask(String taskId) {
        // A complex task's cost is its own runs plus every subtask's.
        List<String> kids = links == null ? List.of() : links.children(taskId);
        List<UsageRecord> records = new java.util.ArrayList<>(store.forTask(taskId));
        kids.forEach(k -> records.addAll(store.forTask(k)));
        records.sort(Comparator.comparing(UsageRecord::at));
        Map<String, String> agentNames = agentNames();
        List<UsageDtos.Total> byTask = kids.isEmpty() ? List.of() : group(records, UsageRecord::taskId,
                id -> id.equals(taskId) ? "" : tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(id));
        List<UsageDtos.Total> byStep = records.stream().allMatch(r -> r.step() == null) ? List.of()
                : group(records, r -> r.step() == null ? "" : r.step(), s -> s);
        return new UsageDtos.Task(records.stream().map(r -> row(r, agentNames)).toList(),
                group(records, UsageRecord::model, m -> m), total(records), byTask, byStep);
    }

    /**
     * Every record from {@code from} to {@code to} as CSV (UTF-8 with a BOM, so spreadsheets read the Chinese):
     * {@code user}'s own, or everyone's (null). For checking against a provider's bill.
     */
    public String exportCsv(String user, Instant from, Instant to, ZoneId zone) {
        Map<String, String> agentNames = agentNames();
        Map<String, String> people = new java.util.HashMap<>();
        users.listUsers().forEach(u -> people.put(u.id(), u.displayName() == null ? u.username() : u.displayName()));
        Map<String, String> titles = new java.util.HashMap<>();
        java.time.format.DateTimeFormatter at = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone);
        StringBuilder csv = new StringBuilder("\uFEFFtime,person,use,agent,task,project,step,cli,model,input,cache_read,"
                + "cache_write,output,reasoning,total,cost_usd,cli_cost_usd,model_calls,tool_calls,peak_context,duration_s,"
                + "outcome,message_id,task_id\n");
        for (UsageRecord r : store.between(user, from, to)) {
            String title = r.taskId() == null ? "" : titles.computeIfAbsent(r.taskId(),
                    id -> tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(""));
            String project = r.projectId() == null ? "" : projectStore == null ? r.projectId()
                    : projectStore.find(r.projectId()).map(com.superagent.core.project.Project::name).orElse(r.projectId());
            List<Object> cells = List.of(at.format(r.at()), people.getOrDefault(r.user(), String.valueOf(r.user())), r.source(),
                    r.agentId() == null ? "" : agentNames.getOrDefault(r.agentId(), r.agentId()), title, project,
                    nz(r.step()), nz(r.cli()), nz(r.model()), r.input(), r.cacheRead(), r.cacheWrite(), r.output(), r.reasoning(),
                    r.total(), r.costUsd() == null ? "" : r.costUsd(), r.cliCostUsd() == null ? "" : r.cliCostUsd(), r.requests(),
                    r.toolCalls(), r.contextTokens(), r.durationMs() / 1000, nz(r.outcome()), nz(r.messageId()), nz(r.taskId()));
            csv.append(cells.stream().map(c -> csvCell(String.valueOf(c))).collect(java.util.stream.Collectors.joining(","))).append('\n');
        }
        return csv.toString();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Quoted when it must be; a leading = + - @ is defused so a spreadsheet doesn't run it as a formula. */
    static String csvCell(String v) {
        String s = !v.isEmpty() && "=+-@".indexOf(v.charAt(0)) >= 0 && !v.matches("-?[0-9.]+") ? "'" + v : v;
        return s.contains(",") || s.contains("\"") || s.contains("\n") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    /** Usage from {@code from} to {@code to}: {@code user}'s own, or everyone's (null) with a breakdown by person. */
    public UsageDtos.Summary summary(String user, Instant from, Instant to, ZoneId zone) {
        GatewayReportMode mode = activeReportMode();
        List<UsageRecord> records = loadForReport(mode, user, from, to);
        Map<String, String> agentNames = agentNames();
        Map<String, String> names = new java.util.HashMap<>();
        if (user == null) {
            users.listUsers().forEach(u -> names.put(u.id(), u.displayName() == null ? u.username() : u.displayName()));
        }
        List<UsageDtos.Total> byDay = group(records, r -> LocalDate.ofInstant(r.at(), zone).toString(), d -> d);
        byDay = byDay.stream().sorted(Comparator.comparing(UsageDtos.Total::key)).toList();
        // Two kinds: a task's runs (its own and choosing its model), and everything else, by agent; and apart from
        // both, the system's own background checks, which are nobody's.
        List<UsageRecord> forSystem = records.stream().filter(r -> SYSTEM.equals(r.user())).toList();
        List<UsageRecord> people = records.stream().filter(r -> !SYSTEM.equals(r.user())).toList();
        List<UsageRecord> forTasks = people.stream().filter(r -> r.taskId() != null).toList();
        List<UsageRecord> forAgents = people.stream().filter(r -> r.taskId() == null).toList();
        Map<String, String> titles = new java.util.HashMap<>();
        forTasks.forEach(r -> titles.computeIfAbsent(r.taskId(), id -> tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(null)));
        java.util.function.UnaryOperator<String> root = rootTask(); // a subtask's runs show under its complex task
        forTasks.forEach(r -> titles.computeIfAbsent(root.apply(r.taskId()), id -> tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(null)));
        List<UsageDtos.Total> byTask = group(forTasks, r -> root.apply(r.taskId()), id -> titles.get(id) == null ? "" : titles.get(id));
        List<UsageDtos.Total> byAgent = group(forAgents, r -> r.agentId() == null ? "" : r.agentId(),
                a -> a.isEmpty() ? "" : agentNames.getOrDefault(a, ""));
        // Gateway settlements lack task/agent ids: they land in agentTotal (taskId null) under the payer.
        Map<String, String> projectNames = projectNames(user);
        boolean adminView = user == null;
        List<UsageDtos.Total> byProject = group(people, r -> r.projectId() == null ? "" : r.projectId(),
                id -> {
                    if (id.isEmpty()) {
                        return "";
                    }
                    String name = projectNames.get(id);
                    if (name != null) {
                        return name;
                    }
                    // Personal view: hide live names for projects the viewer is no longer in.
                    return adminView ? id : "";
                });
        java.time.Duration span = java.time.Duration.between(from, to);
        List<UsageRecord> before = loadForReport(mode, user, from.minus(span), from).stream()
                .filter(r -> !SYSTEM.equals(r.user())).toList();
        UsageDtos.Total system = total(forSystem);
        UsageDtos.Analysis analysis = UsageAnalysis.analyze(people, before,
                user == null && system.costUsd() != null ? system.costUsd() : 0, lookup(agentNames, titles, names), user == null);
        return new UsageDtos.Summary(from, to, total(records), total(forTasks), total(forAgents), byDay,
                latestFirst(byTask), byAgent, group(records, UsageRecord::model, m -> m),
                user == null ? group(people, r -> r.user() == null ? "" : r.user(), u -> names.getOrDefault(u, u)) : List.of(),
                byProject, system, group(forSystem, r -> r.source() + "|" + r.model(), k -> k), analysis, mode.name());
    }

    private GatewayReportMode activeReportMode() {
        if (reportPolicy == null) {
            return GatewayReportMode.LEGACY;
        }
        GatewayReportMode mode = reportPolicy.reportMode();
        if (mode == GatewayReportMode.GATEWAY_PRIMARY && gatewaySettlements == null) {
            log.warn("gateway report mode is GATEWAY_PRIMARY but no GatewaySettlementUsage bean; falling back to LEGACY");
            return GatewayReportMode.LEGACY;
        }
        return mode;
    }

    private List<UsageRecord> loadForReport(GatewayReportMode mode, String user, Instant from, Instant to) {
        if (mode == GatewayReportMode.GATEWAY_PRIMARY) {
            // Settlements in the display window are authoritative totals. Shadow CLI by managed runId
            // even when the settlement fell outside [from,to) (cross-midnight / delayed reconcile).
            List<UsageRecord> settlements = gatewaySettlements.between(user, from, to);
            List<UsageRecord> legacyCandidates = store.between(user, from, to).stream()
                    .filter(r -> !UsageContext.SOURCE_GATEWAY.equals(r.source()))
                    .toList();
            java.util.Set<String> candidateRunIds = new java.util.LinkedHashSet<>();
            for (UsageRecord r : legacyCandidates) {
                String key = shadowKey(r);
                if (key != null) {
                    candidateRunIds.add(key);
                }
            }
            List<UsageRecord> identity = candidateRunIds.isEmpty()
                    ? List.of()
                    : gatewaySettlements.settlementsForRunIds(user, candidateRunIds);
            Map<String, List<UsageRecord>> identityByRun = indexSettlementsByRunId(identity);
            List<UsageRecord> legacy = legacyCandidates.stream()
                    .filter(r -> !shadowedBySettlement(r, identityByRun))
                    .toList();
            if (legacy.isEmpty()) {
                return settlements;
            }
            List<UsageRecord> merged = new ArrayList<>(settlements.size() + legacy.size());
            merged.addAll(settlements);
            merged.addAll(legacy);
            merged.sort(Comparator.comparing(UsageRecord::at, Comparator.nullsLast(Comparator.naturalOrder())));
            return merged;
        }
        // LEGACY / SHADOW: CLI (and other non-gateway) rows only — avoid double-count if any gateway rows exist.
        return store.between(user, from, to).stream()
                .filter(r -> !UsageContext.SOURCE_GATEWAY.equals(r.source()))
                .toList();
    }

    /**
     * Prefer explicit {@link UsageRecord#runId()}; fall back to {@code sessionId} only for rows written before
     * the run_id column (managed path used to stuff runId into sessionId).
     */
    static String shadowKey(UsageRecord r) {
        if (r == null) {
            return null;
        }
        if (r.runId() != null && !r.runId().isBlank()) {
            return r.runId();
        }
        if (r.sessionId() != null && !r.sessionId().isBlank()) {
            return r.sessionId();
        }
        return null;
    }

    static Map<String, List<UsageRecord>> indexSettlementsByRunId(List<UsageRecord> settlements) {
        Map<String, List<UsageRecord>> byRun = new LinkedHashMap<>();
        if (settlements == null) {
            return byRun;
        }
        for (UsageRecord s : settlements) {
            if (s == null || s.runId() == null || s.runId().isBlank()) {
                continue;
            }
            byRun.computeIfAbsent(s.runId(), k -> new ArrayList<>()).add(s);
        }
        return byRun;
    }

    /**
     * Drop a CLI row only when it shares a managed run key with a settlement and matches cli/user
     * (same guards as the pre-runId shadow path). Indexed by runId so large windows stay O(n+m).
     */
    static boolean shadowedBySettlement(UsageRecord cli, Map<String, List<UsageRecord>> settlementsByRunId) {
        if (cli == null || settlementsByRunId == null || settlementsByRunId.isEmpty()) {
            return false;
        }
        String key = shadowKey(cli);
        if (key == null) {
            return false;
        }
        List<UsageRecord> hits = settlementsByRunId.get(key);
        if (hits == null || hits.isEmpty()) {
            return false;
        }
        for (UsageRecord s : hits) {
            if (cli.cli() != null && s.cli() != null && !cli.cli().equals(s.cli())) {
                continue;
            }
            if (cli.user() != null && s.user() != null && !cli.user().equals(s.user())) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Admin ({@code viewer == null}): all company project names via {@link com.superagent.core.project.ProjectStore}.
     * Personal: only membership via {@link com.superagent.core.project.ProjectAccess}; if that bean is absent,
     * return no names (do not fall back to the company-wide store).
     */
    private Map<String, String> projectNames(String viewer) {
        Map<String, String> names = new java.util.HashMap<>();
        if (viewer != null) {
            if (projects != null) {
                projects.projectsOf(viewer).forEach(p -> names.put(p.id(), p.name()));
            }
            return names;
        }
        if (projectStore != null) {
            projectStore.list().forEach(p -> names.put(p.id(), p.name()));
        }
        return names;
    }

    /** Names, tiers and the standard model's price, as the analysis reads them. */
    private UsageAnalysis.Lookup lookup(Map<String, String> agentNames, Map<String, String> titles, Map<String, String> names) {
        List<ModelPriceService.Candidate> offered = prices.candidates();
        Map<String, String> tiers = new java.util.HashMap<>();
        offered.forEach(c -> tiers.put(c.id(), ModelPriceService.TIERS.get(c.rank())));
        String standard = ModelPriceService.fallbackOrder(offered).stream().filter(id -> "standard".equals(tiers.get(id)))
                .findFirst().orElse(null);
        Map<String, String> people = new java.util.HashMap<>(names);
        if (people.isEmpty()) {
            users.listUsers().forEach(u -> people.put(u.id(), u.displayName() == null ? u.username() : u.displayName()));
        }
        return new UsageAnalysis.Lookup() {
            @Override public String agentName(String agentId) { return agentNames.getOrDefault(agentId, ""); }
            @Override public String taskTitle(String taskId) {
                return titles.computeIfAbsent(taskId, id -> tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(""));
            }
            @Override public String taskKind(String taskId) {
                return tasks.findTask(taskId).map(com.superagent.core.task.Task::flow).orElse("");
            }
            @Override public String userName(String user) { return user == null ? "" : people.getOrDefault(user, user); }
            @Override public String projectName(String projectId) {
                return projectStore == null ? projectId
                        : projectStore.find(projectId).map(com.superagent.core.project.Project::name).orElse(projectId);
            }
            @Override public String tier(String model) { return model == null ? null : tiers.get(model); }
            @Override public String standardModel() { return standard; }
            @Override public Double onStandard(UsageRecord r) {
                return standard == null ? null : cost(new TokenUsage(standard, r.input(), r.cacheRead(), r.cacheWrite(),
                        r.cacheWrite1h(), r.output(), r.reasoning(), null));
            }
        };
    }

    static UsageDtos.Total totalOf(List<UsageRecord> records) {
        return total(records);
    }

    static UsageDtos.Total sumOf(String key, String label, List<UsageRecord> records) {
        return sum(key, label, records);
    }

    private static List<UsageDtos.Total> latestFirst(List<UsageDtos.Total> rows) {
        return rows.stream().sorted(Comparator.comparing(UsageDtos.Total::lastAt, Comparator.nullsLast(Comparator.reverseOrder()))).toList();
    }

    private Map<String, String> agentNames() {
        Map<String, String> names = new java.util.HashMap<>();
        for (Agent a : agents.list()) {
            names.put(a.id(), a.name());
        }
        return names;
    }

    private static UsageDtos.Row row(UsageRecord r, Map<String, String> agentNames) {
        return new UsageDtos.Row(r.at(), r.source(), r.user(), r.agentId(),
                r.agentId() == null ? null : agentNames.get(r.agentId()), r.cli(), r.model(), r.input(), r.cacheRead(),
                r.cacheWrite(), r.output(), r.reasoning(), r.total(), r.costUsd(), r.cliCostUsd(), r.taskId(), r.messageId(),
                r.projectId(), r.step(), r.requests(), r.toolCalls(), r.durationMs(), r.contextTokens(), r.outcome());
    }

    /** Totals per key, the most tokens first. */
    private static List<UsageDtos.Total> group(List<UsageRecord> records, Function<UsageRecord, String> key,
                                               Function<String, String> label) {
        Map<String, List<UsageRecord>> by = new LinkedHashMap<>();
        records.forEach(r -> by.computeIfAbsent(String.valueOf(key.apply(r)), k -> new ArrayList<>()).add(r));
        List<UsageDtos.Total> out = new ArrayList<>();
        by.forEach((k, list) -> out.add(sum(k, label.apply(k), list)));
        out.sort(Comparator.comparingLong(UsageDtos.Total::total).reversed());
        return out;
    }

    private static UsageDtos.Total total(List<UsageRecord> records) {
        return sum("total", "total", records);
    }

    private static UsageDtos.Total sum(String key, String label, List<UsageRecord> records) {
        long in = 0, read = 0, write = 0, out = 0, reasoning = 0;
        double usd = 0;
        boolean priced = false, partial = false;
        Map<String, Long> models = new java.util.HashMap<>();
        Instant last = null;
        for (UsageRecord r : records) {
            if (r.model() != null) {
                models.merge(r.model(), r.total(), Long::sum);
            }
            last = last == null || r.at().isAfter(last) ? r.at() : last;
            in += r.input();
            read += r.cacheRead();
            write += r.cacheWrite();
            out += r.output();
            reasoning += r.reasoning();
            if (r.costUsd() != null) {
                usd += r.costUsd();
                priced = true;
            } else {
                partial = true;
            }
        }
        List<String> used = models.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(Map.Entry::getKey).toList();
        return new UsageDtos.Total(key, label, in, read, write, out, reasoning, in + read + write + out,
                priced ? usd : null, partial, records.size(), used, last);
    }
}
