package com.superagent.cost.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.usage.UsageDtos;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.gateway.GatewayReportPolicy;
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
    private com.superagent.core.project.ProjectAccess projects; // null in tests: no project on the records
    private com.superagent.core.project.ProjectStore projectStore; // null in tests: projects show by id
    private com.superagent.platform.quota.UserQuotaService userQuotas; // null in tests: no personal limits

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUserQuotas(com.superagent.platform.quota.UserQuotaService userQuotas) {
        this.userQuotas = userQuotas;
    }
    private com.superagent.platform.provider.ProviderService providers; // null in tests: no model status to keep

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviders(com.superagent.platform.provider.ProviderService providers) {
        this.providers = providers;
    }

    private com.superagent.platform.settings.SettingsService settings; // null in tests: amounts stay in USD

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(com.superagent.platform.settings.SettingsService settings) {
        this.settings = settings;
    }

    /** The company's currency for showing money, and how many of it one USD is. */
    record Display(String currency, double rate) {
        static final Display USD = new Display(com.superagent.platform.settings.SettingsService.USD, 1);

        Double amount(Double usd) {
            return usd == null ? null : usd * rate;
        }

        UsageDtos.Total total(UsageDtos.Total t) {
            return t == null ? null : t.withDisplay(currency, amount(t.costUsd()));
        }

        List<UsageDtos.Total> totals(List<UsageDtos.Total> list) {
            return list == null ? null : list.stream().map(this::total).toList();
        }
    }

    /** Amounts are only shown in another currency, never kept in one: a setting that can't be read leaves them in USD. */
    Display display() {
        if (settings == null) {
            return Display.USD;
        }
        try {
            if (!com.superagent.platform.settings.SettingsService.CNY.equals(settings.displayCurrency())) {
                return Display.USD;
            }
            return new Display(com.superagent.platform.settings.SettingsService.CNY, settings.cnyExchangeRate().doubleValue());
        } catch (RuntimeException e) {
            log.warn("Could not read the usage display currency, showing USD: {}", e.toString());
            return Display.USD;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLinks(com.superagent.core.task.TaskLinkStore links) {
        this.links = links;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGatewayReport(ObjectProvider<GatewayReportPolicy> policy) {
        this.reportPolicy = policy == null ? null : policy.getIfAvailable();
    }

    /** Tests wire report mode without Spring. */
    void setGatewayReportForTest(GatewayReportPolicy policy) {
        this.reportPolicy = policy;
    }

    private ObjectProvider<com.superagent.core.usage.OwnAccountBilling> ownAccounts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOwnAccountBilling(ObjectProvider<com.superagent.core.usage.OwnAccountBilling> ownAccounts) {
        this.ownAccounts = ownAccounts;
    }

    /** No company setting to ask (a test, a deployment without employees' computers): the default, the company's. */
    private boolean companyPaysOwnAccounts() {
        com.superagent.core.usage.OwnAccountBilling b = ownAccounts == null ? null : ownAccounts.getIfAvailable();
        return b == null || b.companyPays();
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
        // On a computer's own sign-in: the company's spend unless it said otherwise, then priced like any other run.
        boolean theirs = context.localAccount() && !companyPaysOwnAccounts();
        boolean first = true;
        for (TokenUsage u : used) {
            if (u.nothingUsed()) {
                continue;
            }
            // On an employee's own account their plan prices it (Qoder in its own credits): tokens only, no estimate.
            Double usd = theirs ? null : cost(u);
            // The run's tools and time go on its first model only, so adding records up counts them once.
            store.save(new UsageRecord(UUID.randomUUID().toString(), now, context.user(), context.source(),
                    context.agentId(), context.taskId(), context.sessionId(), context.cli(), u.model(), u.input(),
                    u.cacheRead(), u.cacheWrite(), u.cacheWrite1h(), u.output(), u.reasoning(), u.contextTokens(), usd,
                    theirs ? null : u.cliCostUsd(), context.messageId(), project, context.step(), u.requests(),
                    first ? stats.toolCalls() : 0, first ? stats.durationMs() : 0, stats.outcome(), context.runId(),
                    theirs ? UsageRecord.LOCAL : null));
            first = false;
            if (usd != null) {
                total = (total == null ? 0 : total) + usd;
            }
            // A real run's answer is the model check, for free (the background's own checks record their result).
            if (providers != null && !SYSTEM.equals(context.user())) {
                providers.answered(context.cli(), u.model());
            }
        }
        if (userQuotas != null && context.user() != null && !SYSTEM.equals(context.user())) {
            try {
                userQuotas.afterUsage(context.user()); // their spend moved: tell them when a level is crossed
            } catch (RuntimeException e) {
                log.warn("could not update {}'s quota after a run: {}", context.user(), e.getMessage());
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
        Display display = byMessage.isEmpty() ? Display.USD : display();
        byMessage.forEach((id, rows) -> {
            boolean partial = rows.stream().anyMatch(r -> r.costUsd() == null && r.total() > 0);
            Double usd = rows.stream().allMatch(r -> r.costUsd() == null) ? null
                    : rows.stream().map(UsageRecord::costUsd).filter(java.util.Objects::nonNull).mapToDouble(Double::doubleValue).sum();
            out.add(new UsageDtos.Turn(id, usd, partial, rows.stream().mapToLong(UsageRecord::total).sum(),
                    rows.stream().mapToLong(UsageRecord::contextTokens).max().orElse(0),
                    rows.stream().mapToInt(UsageRecord::requests).sum(), rows.stream().mapToInt(UsageRecord::toolCalls).sum(),
                    rows.stream().mapToLong(UsageRecord::durationMs).sum(), rows.get(rows.size() - 1).outcome(),
                    rows.stream().map(UsageRecord::model).filter(java.util.Objects::nonNull).distinct().toList(),
                    parts(rows), display.currency(), display.amount(usd)));
        });
        return out;
    }

    /** The rows' tokens and, where every row is priced, their cost, by kind of token. */
    UsageDtos.Parts parts(List<UsageRecord> rows) {
        long in = 0, write = 0, read = 0, outTokens = 0;
        double[] usd = new double[4];
        boolean priced = true;
        for (UsageRecord r : rows) {
            in += r.input();
            write += r.cacheWrite();
            read += r.cacheRead();
            outTokens += r.output(); // as cost() bills it
            Optional<ModelPriceService.Price> found = r.model() == null ? Optional.empty() : prices.price(r.model());
            if (found.isEmpty()) {
                priced = false;
                continue;
            }
            ModelPriceService.Price p = found.get();
            double readPrice = p.cacheRead() != null ? p.cacheRead() : p.input() * CACHE_READ;
            double writePrice = p.cacheWrite() != null ? p.cacheWrite() : p.input() * CACHE_WRITE;
            long hour = Math.min(r.cacheWrite1h(), r.cacheWrite());
            usd[0] += r.input() * p.input() / 1_000_000;
            usd[1] += ((r.cacheWrite() - hour) * writePrice + hour * p.input() * CACHE_WRITE_1H) / 1_000_000;
            usd[2] += r.cacheRead() * readPrice / 1_000_000;
            usd[3] += r.output() * p.output() / 1_000_000;
        }
        return priced ? new UsageDtos.Parts(in, write, read, outTokens, usd[0], usd[1], usd[2], usd[3])
                : new UsageDtos.Parts(in, write, read, outTokens, null, null, null, null);
    }

    public UsageDtos.Task forTask(String taskId) {
        // A complex task's cost is its own runs plus every subtask's.
        List<String> kids = links == null ? List.of() : links.children(taskId);
        List<UsageRecord> records = new java.util.ArrayList<>(store.forTask(taskId));
        kids.forEach(k -> records.addAll(store.forTask(k)));
        records.removeIf(r -> UsageContext.SOURCE_GATEWAY.equals(r.source()));
        records.sort(Comparator.comparing(UsageRecord::at));
        Map<String, String> agentNames = agentNames();
        List<UsageDtos.Total> byTask = kids.isEmpty() ? List.of() : group(records, UsageRecord::taskId,
                id -> id.equals(taskId) ? "" : tasks.findTask(id).map(com.superagent.core.task.Task::title).orElse(id));
        List<UsageDtos.Total> byStep = records.stream().allMatch(r -> r.step() == null) ? List.of()
                : group(records, r -> r.step() == null ? "" : r.step(), s -> s);
        Display d = display();
        return new UsageDtos.Task(records.stream().map(r -> row(r, agentNames)).toList(),
                d.totals(group(records, UsageRecord::model, m -> m)), d.total(total(records)), d.totals(byTask),
                d.totals(byStep), d.currency(), d.rate());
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
            if (UsageContext.SOURCE_GATEWAY.equals(r.source())) {
                continue; // shadow rows stay in the store for recon; ordinary CSV matches the usage page
            }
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

    /** Every model by what was spent on it from {@code from} to {@code to}, the system's own checks included. */
    public UsageDtos.ModelsPage models(Instant from, Instant to, int page, int size) {
        List<UsageRecord> records = store.between(null, from, to);
        List<UsageDtos.Total> ranked = new ArrayList<>(group(records, UsageRecord::model, m -> m));
        ranked.sort(Comparator.comparing((UsageDtos.Total t) -> t.costUsd() == null ? -1 : t.costUsd()).reversed()
                .thenComparing(Comparator.comparingLong(UsageDtos.Total::total).reversed()));
        java.util.Set<String> seen = new java.util.HashSet<>();
        ranked.forEach(t -> seen.add(t.key()));
        prices.candidates().stream().map(ModelPriceService.Candidate::id).filter(id -> !seen.contains(id)).sorted()
                .forEach(id -> ranked.add(sum(id, id, List.of())));
        int pageSize = Math.max(1, Math.min(size, 100));
        int pages = Math.max(1, (ranked.size() + pageSize - 1) / pageSize);
        int current = Math.min(Math.max(1, page), pages);
        Display d = display();
        return new UsageDtos.ModelsPage(d.totals(ranked.stream().skip((long) (current - 1) * pageSize).limit(pageSize).toList()),
                ranked.size(), current, pageSize, total(records).costUsd(), d.currency(), d.rate());
    }

    /**
     * Every person in the company ranked by what they spent from {@code from} to {@code to}, those who spent nothing
     * included (last, by name), one page at a time.
     */
    public UsageDtos.PeoplePage people(Instant from, Instant to, int page, int size) {
        List<UsageRecord> records = store.between(null, from, to).stream().filter(r -> !SYSTEM.equals(r.user())).toList();
        java.time.Duration span = java.time.Duration.between(from, to);
        List<UsageRecord> before = store.between(null, from.minus(span), from).stream().filter(r -> !SYSTEM.equals(r.user())).toList();
        Map<String, String> names = new java.util.HashMap<>();
        List<com.superagent.core.user.User> all = users.listUsers();
        all.forEach(u -> names.put(u.id(), u.displayName() == null ? u.username() : u.displayName()));
        List<UsageDtos.Person> ranked = new ArrayList<>(UsageAnalysis.people(records, before,
                lookup(agentNames(), new java.util.HashMap<>(), names)));
        java.util.Set<String> seen = new java.util.HashSet<>();
        ranked.forEach(p -> seen.add(p.user()));
        all.stream().filter(u -> !seen.contains(u.id()))
                .sorted(Comparator.comparing(u -> names.getOrDefault(u.id(), u.id())))
                .forEach(u -> ranked.add(new UsageDtos.Person(u.id(), names.get(u.id()), null, null, 0, 0, null, 0, null,
                        null, 0, 0, 0, null)));
        int pageSize = Math.max(1, Math.min(size, 100));
        int pages = Math.max(1, (ranked.size() + pageSize - 1) / pageSize);
        int current = Math.min(Math.max(1, page), pages);
        Double usd = records.stream().allMatch(r -> r.costUsd() == null) ? null
                : records.stream().map(UsageRecord::costUsd).filter(java.util.Objects::nonNull).mapToDouble(Double::doubleValue).sum();
        Display d = display();
        return new UsageDtos.PeoplePage(ranked.stream().skip((long) (current - 1) * pageSize).limit(pageSize).toList(),
                ranked.size(), current, pageSize, usd, d.currency(), d.rate());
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
        if (user == null && !forSystem.isEmpty()) {
            // The company view's "where it went" shows the system's own checks too: nobody's, but still the company's money.
            List<UsageDtos.Total> bySource = new ArrayList<>(group(records, UsageRecord::source, s -> s));
            bySource.sort(Comparator.comparing((UsageDtos.Total t) -> t.costUsd() == null ? -1 : t.costUsd()).reversed());
            analysis = new UsageDtos.Analysis(analysis.previous(), bySource, analysis.byProject(), analysis.top(),
                    analysis.insights(), analysis.metrics(), analysis.people());
        }
        Display d = display();
        UsageDtos.Analysis shown = analysis == null ? null : new UsageDtos.Analysis(d.total(analysis.previous()),
                d.totals(analysis.bySource()), d.totals(analysis.byProject()), analysis.top(), analysis.insights(),
                analysis.metrics(), analysis.people());
        return new UsageDtos.Summary(from, to, d.total(total(records)), d.total(total(forTasks)), d.total(total(forAgents)),
                d.totals(byDay), d.totals(latestFirst(byTask)), d.totals(byAgent), d.totals(group(records, UsageRecord::model, m -> m)),
                user == null ? d.totals(group(people, r -> r.user() == null ? "" : r.user(), u -> names.getOrDefault(u, u))) : List.of(),
                d.totals(byProject), d.total(system), d.totals(group(forSystem, r -> r.source() + "|" + r.model(), k -> k)), shown,
                mode.name(), d.currency(), d.rate(),
                d.total(total(records.stream().filter(UsageRecord::localAccount).toList())));
    }

    /**
     * Product reports always use the CLI (and other non-gateway) rows. Saved {@code GATEWAY_PRIMARY} /
     * {@code SHADOW} settings are ignored so an upgrade after the quota-ledger split cannot change billed totals;
     * shadow rows remain in the store for reconciliation.
     */
    private GatewayReportMode activeReportMode() {
        return GatewayReportMode.LEGACY;
    }

    private List<UsageRecord> loadForReport(GatewayReportMode mode, String user, Instant from, Instant to) {
        return store.between(user, from, to).stream()
                .filter(r -> !UsageContext.SOURCE_GATEWAY.equals(r.source()))
                .toList();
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
