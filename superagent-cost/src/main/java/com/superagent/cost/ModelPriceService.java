package com.superagent.cost;

import com.superagent.api.provider.ModelPricesDto;
import com.superagent.api.provider.ProviderModelDto;
import com.superagent.core.provider.ModelCliSetting;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.provider.ProviderService;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.tenant.CompanyService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * What each model that can run costs. Tasks are matched to the cheapest model able to do them, token usage is turned
 * into money, and the system's small jobs go to the cheapest model, all by these prices. Worked out afresh on every
 * use from what can run at that moment, so a model that starts passing its probe is in on the next call.
 *
 * <p>Prices come from what the admin set by hand ({@code cost.price.<model>}: a relay may bill its own prices), else the
 * last directory download, else what was saved for models seen before ({@code cost.fact.<model>}), else the snapshot in
 * the jar. The directory is read daily, and hourly while a model that can run has no price. The admin can keep a model
 * out of tasks ({@code cost.task-off.<model>}).
 *
 * <p>What the CLIs can run and what the company offers its people are two lists: the admin adds models to the company's
 * list from those that can run ({@code cost.open.<model>} = on / off), and only the ones added and switched on are used,
 * by chats and tasks alike. A company that never set its list up ({@code cost.open.initialized} absent) offers everything
 * that can run, as before; the list is filled with those the first time the admin opens it.
 */
@Service
public class ModelPriceService implements ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelPriceService.class);
    private static final String FACT = "cost.fact.";
    private static final String MANUAL = "cost.price.";
    private static final String TASK_OFF = "cost.task-off.";
    private static final String TIER = "cost.tier.";
    private static final String OPEN = "cost.open.";
    private static final String OPEN_SET_UP = "cost.open.initialized";
    /** An admin's pick for a tier's recommendation ({@code cost.recommend.<tier>}); absent: the cheapest usable one. */
    private static final String RECOMMEND = "cost.recommend.";
    private static final Duration FULL_REFRESH = Duration.ofHours(24);
    private static final Duration RETRY_UNPRICED = Duration.ofHours(1);

    /**
     * A model's tier, cheapest to strongest: what a task's difficulty (easy / medium / hard) is matched to. By price
     * among the models that can run now (the cheapest third basic, the dearest third advanced; an unpriced one standard),
     * unless the admin set it ({@code cost.tier.<model>}).
     */
    public static final String BASIC = "basic";
    public static final String STANDARD = "standard";
    public static final String ADVANCED = "advanced";
    public static final List<String> TIERS = List.of(BASIC, STANDARD, ADVANCED);

    /**
     * A model that can run now and what it costs (USD per million tokens; prices null when unknown). {@code released}
     * is its release date as the directory has it; {@code forTasks} whether tasks may run on it; {@code tier} its tier
     * (one of {@link #TIERS}; null read as standard).
     */
    public record Candidate(String id, String cli, Double input, Double output, Double cacheRead, Double cacheWrite,
                            String released, String source, boolean manual, boolean forTasks, String tier) {

        public Candidate(String id, String cli, Double input, Double output, Double cacheRead, Double cacheWrite,
                         String released, String source, boolean manual, boolean forTasks) {
            this(id, cli, input, output, cacheRead, cacheWrite, released, source, manual, forTasks, null);
        }

        /** One number to compare by (three tokens read per one written); unknown prices sort last. */
        public double blended() {
            return input == null || output == null ? Double.MAX_VALUE : (3 * input + output) / 4;
        }

        public boolean priced() {
            return input != null && output != null;
        }

        /** The tier's place, 0 (basic) to 2 (advanced). */
        public int rank() {
            int i = tier == null ? -1 : TIERS.indexOf(tier);
            return i < 0 ? 1 : i;
        }
    }

    /** List prices in USD per million tokens; the cache ones are null when nobody listed them. */
    public record Price(double input, double output, Double cacheRead, Double cacheWrite, String source) {
    }

    /** How long a model that failed is passed over before it's tried again. */
    private static final Duration COOL_DOWN = Duration.ofMinutes(10);

    private final ProviderService providers;
    private final SystemSettingStore store;
    private com.superagent.platform.apikey.ApiKeyService apiKeys;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setApiKeys(com.superagent.platform.apikey.ApiKeyService apiKeys) { this.apiKeys = apiKeys; }

    /** Keep the catalogue and saved list in sync after a Key or its completed check changes. */
    @org.springframework.context.event.EventListener
    public void onKeyModelsChanged(com.superagent.platform.apikey.ApiKeyService.ModelsChanged event) {
        if (apiKeys == null) return;
        java.util.Map<String, String> clis = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> keys = new java.util.HashMap<>();
        apiKeys.discover().forEach(m -> {
            clis.putIfAbsent(m.id(), m.cli());
            keys.computeIfAbsent(m.id(), ignored -> new java.util.ArrayList<>()).add(m.keyName());
        });
        if (providers.localLogins().stream().anyMatch(l -> "codex".equals(l.cli()) && l.loggedIn())) {
            providers.localLoginModels().stream().filter(m -> "ok".equals(m.status()))
                    .forEach(m -> clis.putIfAbsent(m.id(), "codex"));
        }
        setDiscovered(clis, keys);
        for (String id : event.removed()) {
            if (!clis.containsKey(id) && onList(store.all().get(OPEN + id))) {
                store.put(OPEN + id, null);
            }
        }
    }
    private com.superagent.platform.settings.SettingsService settings; // null in tests: no default model
    private org.springframework.context.ApplicationEventPublisher events; // null in tests: nobody told
    // Keyed by company + "/" + model: one company's failing key or relay says nothing about another's.
    /** Models the company's keys can reach, mapped to the CLI their vendor owns; set by the Models page's refresh. */
    private record DiscoveredCatalog(java.util.Map<String, String> clis, java.util.Map<String, java.util.List<String>> keys) { }
    private final java.util.Map<String, DiscoveredCatalog> discoveredByCompany = new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.Map<String, Instant> failedUntil = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, String> failedWhy = new java.util.concurrent.ConcurrentHashMap<>();
    /** Per company: the default model conversations were last moved off; absent while they run on it. */
    private final java.util.Map<String, String> standingIn = new java.util.concurrent.ConcurrentHashMap<>();
    private final String catalogUrl;
    private final long checkSeconds;
    private final ModelCatalog bundled;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "model-catalog");
        t.setDaemon(true);
        return t;
    });

    private volatile ModelCatalog downloaded;
    private volatile Instant downloadedAt;
    private volatile Instant triedAt;
    private volatile String catalogError;

    private final CompanyService companies;

    public ModelPriceService(CompanyService companies, ProviderService providers, SystemSettingStore store,
                             @Value("${superagent.cost.catalog-url:https://models.dev/api.json}") String catalogUrl,
                             @Value("${superagent.cost.catalog-check-seconds:600}") long checkSeconds) {
        this.companies = companies;
        this.providers = providers;
        this.store = store;
        this.catalogUrl = catalogUrl;
        this.checkSeconds = checkSeconds;
        try (InputStream in = getClass().getResourceAsStream("/model-catalog-snapshot.json")) {
            this.bundled = ModelCatalog.parse(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Autowired(required = false)
    void setSettings(com.superagent.platform.settings.SettingsService settings) {
        this.settings = settings;
    }

    @Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                java.util.concurrent.atomic.AtomicBoolean unpriced = new java.util.concurrent.atomic.AtomicBoolean();
                companies.forEach(() -> {
                    if (candidates().stream().anyMatch(c -> !c.priced())) {
                        unpriced.set(true);
                    }
                });
                if (due(unpriced.get())) {
                    ModelCatalog fresh = download();
                    if (fresh != null) {
                        companies.forEach(() -> saveFacts(fresh));
                    }
                }
            } catch (RuntimeException e) {
                log.warn("model price check failed: {}", e.toString());
            }
        }, 0, checkSeconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    // --- what can run, at what price ---

    /** Every model people may use now (on the company's list, switched on, and able to run), cheapest first (unpriced last). */
    public List<Candidate> candidates() {
        return listed().stream().filter(Listed::usable).map(Listed::candidate).toList();
    }

    /**
     * A model one of the CLIs offers: {@code available} when its last check saw it answer (then {@code candidate.cli()}
     * is the CLI that runs it), else the CLI that lists it. {@code added}: on the company's list; {@code enabled}: switched on there.
     */
    private record Listed(Candidate candidate, boolean available, boolean tierManual, String autoTier, boolean added,
                          boolean enabled) {
        boolean usable() {
            return available && added && enabled;
        }
    }

    /** Every model the managed CLIs list, with prices and tiers; the ones that can run first, each part cheapest first. */
    private List<Listed> listed() {
        Map<String, String> saved = store.all();
        Map<String, String> clis = new LinkedHashMap<>();
        Map<String, Boolean> available = new LinkedHashMap<>();
        DiscoveredCatalog catalog = discoveredByCompany.get(TenantContext.require());
        if (catalog == null) {
            for (ProviderCatalog.Entry e : ProviderCatalog.all()) {
                if (!providers.enabled(e.key())) {
                    continue;
                }
                for (ProviderModelDto m : providers.storedModels(e.key())) {
                    if (m.canInfer()) {
                        providers.cliFor(m.id()).ifPresent(cli -> {
                            clis.put(m.id(), cli);
                            available.put(m.id(), true);
                        });
                    }
                    clis.putIfAbsent(m.id(), e.key());
                    available.putIfAbsent(m.id(), false);
                }
            }
        }
        // A model on the company's list that no CLI lists any more still shows, as one that can't run.
        saved.keySet().stream().filter(k -> k.startsWith(OPEN) && !k.equals(OPEN_SET_UP) && onList(saved.get(k)))
                .map(k -> k.substring(OPEN.length()))
                .forEach(id -> {
                    clis.putIfAbsent(id, null);
                    available.putIfAbsent(id, false);
                });
        (catalog == null ? java.util.Map.<String, String>of() : catalog.clis()).forEach((id, cli) -> {
            clis.putIfAbsent(id, cli);
            // The explicit refresh just listed this from a healthy key (or checked local Codex login).
            available.put(id, true);
        });
        List<Candidate> all = clis.entrySet().stream().map(e -> {
            String id = e.getKey();
            String manualCli = saved.get(ModelCliSetting.key(id));
            String chosenCli = manualCli != null && !manualCli.isBlank() ? manualCli : e.getValue();
            Optional<ModelCatalog.Fact> manual = decode(saved.get(MANUAL + id));
            Optional<ModelCatalog.Fact> f = manual.or(() -> fact(id, saved));
            boolean forTasks = !"true".equals(saved.get(TASK_OFF + id));
            return f.map(x -> new Candidate(id, chosenCli, x.input(), x.output(), x.cacheRead(), x.cacheWrite(),
                            x.released(), x.source(), manual.isPresent(), forTasks))
                    .orElse(new Candidate(id, chosenCli, null, null, null, null, null, null, false, forTasks));
        }).sorted(Comparator.comparingDouble(Candidate::blended).thenComparing(Candidate::id)).toList();
        boolean setUp = saved.containsKey(OPEN_SET_UP);
        java.util.function.Predicate<String> added = id -> !setUp || onList(saved.get(OPEN + id));
        java.util.function.Predicate<String> enabled = id -> !setUp || "on".equals(saved.get(OPEN + id));
        // Tiers split the models people may use: the ones tasks pick from. One that isn't offered gets the tier it
        // would have among those plus itself, so the admin sees where adding it would put it.
        List<Candidate> offered = all.stream().filter(c -> available.get(c.id()) && added.test(c.id()) && enabled.test(c.id())).toList();
        Map<String, String> auto = new LinkedHashMap<>(autoTiers(offered));
        all.stream().filter(c -> available.get(c.id()) && !auto.containsKey(c.id())).forEach(c -> {
            List<Candidate> with = new java.util.ArrayList<>(offered);
            with.add(c);
            with.sort(Comparator.comparingDouble(Candidate::blended).thenComparing(Candidate::id));
            auto.put(c.id(), autoTiers(with).get(c.id()));
        });
        return all.stream().map(c -> {
            String set = saved.get(TIER + c.id());
            boolean manual = set != null && TIERS.contains(set);
            String tier = manual ? set : auto.getOrDefault(c.id(), STANDARD);
            Candidate t = new Candidate(c.id(), c.cli(), c.input(), c.output(), c.cacheRead(), c.cacheWrite(), c.released(),
                    c.source(), c.manual(), c.forTasks(), tier);
            return new Listed(t, available.get(c.id()), manual, auto.get(c.id()), added.test(c.id()), enabled.test(c.id()));
        }).sorted(Comparator.comparing((Listed l) -> !l.available())).toList();
    }

    /**
     * Tiers by price: cheapest third basic, middle third standard, dearest third advanced, each model placed by the
     * middle of its slot (one model alone is standard, two are basic and advanced); unpriced standard.
     */
    public static Map<String, String> autoTiers(List<Candidate> cheapestFirst) {
        List<Candidate> priced = cheapestFirst.stream().filter(Candidate::priced).toList();
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < priced.size(); i++) {
            out.put(priced.get(i).id(), TIERS.get(Math.min(2, (2 * i + 1) * 3 / (2 * priced.size()))));
        }
        cheapestFirst.stream().filter(c -> !c.priced()).forEach(c -> out.put(c.id(), STANDARD));
        return out;
    }

    /** What {@code model} costs: what the admin set, else its list price. */
    public Optional<Price> price(String model) {
        if (model == null || model.isBlank()) {
            return Optional.empty();
        }
        Map<String, String> saved = store.all();
        String id = model.strip();
        return decode(saved.get(MANUAL + id)).or(() -> fact(id, saved))
                .map(f -> new Price(f.input(), f.output(), f.cacheRead(), f.cacheWrite(), f.source()));
    }

    @Override
    public Optional<ModelChoice> cheapest() {
        return candidates().stream().filter(Candidate::priced).findFirst()
                .or(() -> candidates().stream().findFirst())
                .map(c -> new ModelChoice(c.id(), c.cli()));
    }

    // --- conversations: the default model, or a stand-in nobody has to notice ---

    @Override
    public List<String> chatModels() {
        String def = settings == null ? null : settings.agentDefaultModel();
        List<Candidate> runnable = candidates();
        java.util.function.Predicate<String> usable = id -> runnable.stream().anyMatch(c -> c.id().equals(id)) && !coolingDown(id);
        if (def == null) { // none set: the best of the standard tier, not the dearest model there is
            List<String> order = fallbackOrder(runnable);
            List<String> live = order.stream().filter(usable).toList();
            return live.isEmpty() ? order : live;
        }
        List<String> out = new java.util.ArrayList<>();
        if (usable.test(def)) {
            out.add(def);
        }
        settings.backupModels().stream().filter(usable).filter(m -> !out.contains(m)).forEach(out::add);
        fallbackOrder(runnable).stream().filter(usable).filter(m -> !out.contains(m)).forEach(out::add);
        if (out.isEmpty()) {
            out.add(def); // nothing else either: keep trying the default
        }
        noteStandIn(def, out.get(0));
        return out;
    }

    /**
     * Where conversations go without a default (or once it and the backups are out): the standard tier, its strongest
     * first; then up to the advanced tier, its cheapest first; then down to the basic tier, its strongest first. Chats
     * re-read their whole context on every tool call, so the dearest model is the last resort, not the first pick.
     */
    public static List<String> fallbackOrder(List<Candidate> runnable) {
        int[] preference = {2, 0, 1}; // basic, standard, advanced → standard first, then advanced, then basic
        return runnable.stream().sorted(Comparator.comparingInt((Candidate c) -> preference[c.rank()])
                        .thenComparingDouble(c -> c.rank() == 2 ? c.blended() : -c.blended()))
                .map(Candidate::id).toList();
    }

    @Override
    public void reportFailure(String model, String error) {
        if (model == null) {
            return;
        }
        failedUntil.put(failureKey(model), Instant.now().plus(COOL_DOWN));
        failedWhy.put(failureKey(model), error == null ? "" : error.length() > 300 ? error.substring(0, 300) + "…" : error);
        log.warn("model {} failed, passed over for {} min: {}", model, COOL_DOWN.toMinutes(), error);
        providers.cliFor(model).ifPresent(cli -> providers.verifySoon(cli, model)); // the check decides whether it's down
    }

    private static String failureKey(String model) {
        return TenantContext.require() + "/" + model;
    }

    private boolean coolingDown(String model) {
        String key = failureKey(model);
        Instant until = failedUntil.get(key);
        if (until == null) {
            return false;
        }
        if (until.isBefore(Instant.now())) {
            failedUntil.remove(key); // its time is up: try it again
            return false;
        }
        return true;
    }

    /** Tells the admins once when conversations leave the default model, and once when they're back on it. */
    private synchronized void noteStandIn(String def, String inUse) {
        String company = TenantContext.require();
        String was = standingIn.get(company);
        boolean down = !def.equals(inUse);
        if (down == (was != null) && (!down || def.equals(was))) {
            return;
        }
        if (down) {
            standingIn.put(company, def);
        } else {
            standingIn.remove(company);
        }
        String why = down ? failedWhy.getOrDefault(failureKey(def), "没通过可用性检查") : null;
        log.warn(down ? "default model {} can't run: conversations use {}" : "default model {} works again", def, inUse);
        if (events != null) {
            events.publishEvent(new com.superagent.core.notice.NoticeEvents.DefaultModelChanged(def, inUse, down, why));
        }
    }

    private Optional<ModelCatalog.Fact> fact(String id, Map<String, String> saved) {
        ModelCatalog latest = downloaded;
        Optional<ModelCatalog.Fact> f = latest == null ? Optional.empty() : latest.find(id);
        return f.or(() -> decode(saved.get(FACT + id))).or(() -> bundled.find(id));
    }

    // --- the directory ---

    // The directory itself is platform-wide (one download for every company); the prices saved from it are not.
    private boolean due(boolean unpriced) {
        Instant now = Instant.now();
        if (downloadedAt == null || downloadedAt.plus(FULL_REFRESH).isBefore(now)) {
            return triedAt == null || triedAt.plus(RETRY_UNPRICED).isBefore(now);
        }
        return unpriced && triedAt.plus(RETRY_UNPRICED).isBefore(now);
    }

    /** Downloads the directory and saves the current company's prices from it; a failure keeps what's known. */
    public void refresh() {
        ModelCatalog fresh = download();
        if (fresh != null) {
            saveFacts(fresh);
        }
    }

    /** The fresh directory, or null when it couldn't be read (the error shows on the admin page). */
    private ModelCatalog download() {
        triedAt = Instant.now();
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NORMAL).build();
            HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(URI.create(catalogUrl))
                    .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = res.body()) {
                if (res.statusCode() != 200) {
                    throw new IOException("HTTP " + res.statusCode());
                }
                ModelCatalog catalog = ModelCatalog.parse(body);
                useCatalog(catalog);
                catalogError = null;
                log.info("model price directory read: {} models", catalog.size());
                return catalog;
            }
        } catch (IOException | RuntimeException e) {
            catalogError = e.getMessage() == null ? e.toString() : e.getMessage();
            log.warn("could not read the model price directory: {}", catalogError);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /** Saves the current company's in-use model prices from {@code catalog}, so a restart without network has them. */
    private void saveFacts(ModelCatalog catalog) {
        Map<String, String> saved = store.all();
        for (Candidate c : candidates()) {
            catalog.find(c.id()).map(ModelPriceService::encode).filter(v -> !v.equals(saved.get(FACT + c.id())))
                    .ifPresent(v -> store.put(FACT + c.id(), v));
        }
    }

    private static String encode(ModelCatalog.Fact f) {
        return f.input() + "|" + f.output() + "|" + (f.released() == null ? "" : f.released()) + "|" + f.source()
                + "|" + (f.cacheRead() == null ? "" : f.cacheRead()) + "|" + (f.cacheWrite() == null ? "" : f.cacheWrite());
    }

    private static Optional<ModelCatalog.Fact> decode(String v) {
        if (v == null || v.isBlank()) {
            return Optional.empty();
        }
        String[] p = v.split("\\|", -1);
        try {
            return Optional.of(new ModelCatalog.Fact(Double.parseDouble(p[0]), Double.parseDouble(p[1]),
                    p.length > 2 && !p[2].isEmpty() ? p[2] : null, p.length > 3 ? p[3] : "manual",
                    optionalPrice(p, 4), optionalPrice(p, 5))); // older saves have 4 parts
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Double optionalPrice(String[] parts, int i) {
        return parts.length > i && !parts[i].isEmpty() ? Double.valueOf(parts[i]) : null;
    }

    // --- the admin's page ---

    /**
     * The company's model list (each with whether it can run now and whether it's switched on), and the models that can
     * run but aren't on it yet. The first time, the list starts as everything that can run (what was offered before).
     */
    /** What the keys discovered this time; the Models page shows these alongside the CLIs' own catalogs. */
    public void setDiscovered(java.util.Map<String, String> cliById, java.util.Map<String, java.util.List<String>> keysById) {
        discoveredByCompany.put(TenantContext.require(), new DiscoveredCatalog(java.util.Map.copyOf(cliById), java.util.Map.copyOf(keysById)));
    }

    public ModelPricesDto overview() {
        setUpList();
        List<Listed> all = listed();
        java.util.Map<String, String> saved = store.all();
        // The recommended model in each tier: the cheapest one that is on the list, switched on, runnable and open to tasks.
        java.util.Map<String, String> recommended = new java.util.HashMap<>();
        java.util.Map<String, Double> best = new java.util.HashMap<>();
        all.stream().filter(l -> l.added() && l.enabled() && l.available() && l.candidate().forTasks()).forEach(l -> {
            String tier = tierOf(l);
            double price = l.candidate().blended();
            if (!best.containsKey(tier) || price < best.get(tier)) {
                best.put(tier, price);
                recommended.put(tier, l.candidate().id());
            }
        });
        // An admin's pick wins over the cheapest one, as long as that model is still on the list.
        for (String tier : List.of(BASIC, STANDARD, ADVANCED)) {
            String picked = saved.get(RECOMMEND + tier);
            if (picked != null && !picked.isBlank()
                    && all.stream().anyMatch(l -> l.added() && tier.equals(tierOf(l)) && l.candidate().id().equals(picked))) {
                recommended.put(tier, picked);
            }
        }
        List<ModelPricesDto.Model> models = all.stream().filter(Listed::added)
                .map(l -> dto(l, recommended, saved)).toList();
        List<ModelPricesDto.Model> addable = all.stream().filter(l -> l.available() && !l.added())
                .map(l -> dto(l, recommended, saved)).toList();
        return new ModelPricesDto(models, addable, downloadedAt, catalogError);
    }

    private static String tierOf(Listed listed) {
        return listed.candidate().tier() == null ? STANDARD : listed.candidate().tier();
    }

    private ModelPricesDto.Model dto(Listed l, java.util.Map<String, String> recommendedByTier,
                                     java.util.Map<String, String> saved) {
        Candidate c = l.candidate();
        String manualCli = saved.get(ModelCliSetting.key(c.id()));
        String tier = c.tier() == null ? STANDARD : c.tier();
        boolean recommended = c.id().equals(recommendedByTier.get(tier));
        boolean recommendedManual = recommended && c.id().equals(saved.get(RECOMMEND + tier));
        return new ModelPricesDto.Model(c.id(), c.cli(), c.input(), c.output(), c.cacheRead(), c.cacheWrite(),
                c.released(), c.source(), c.manual(), c.forTasks(), l.available(), c.tier(), l.autoTier(), l.tierManual(),
                l.enabled(), manualCli != null && !manualCli.isBlank(), providers.installed(c.cli()),
                cliOptions(), recommended, recommendedManual,
                java.util.Optional.ofNullable(discoveredByCompany.get(TenantContext.require()))
                        .map(catalog -> catalog.keys().getOrDefault(c.id(), List.of())).orElse(List.of()));
    }

    /**
     * Every installed CLI. Protocol cannot narrow this: a gateway may serve a vendor's model over the other
     * protocol (deepseek-r1 over OpenAI chat, say), so only a real check tells whether a choice works.
     */
    private List<String> cliOptions() {
        return ProviderCatalog.all().stream()
                .filter(e -> e.supported() && providers.installed(e.key()))
                .map(ProviderCatalog.Entry::key).sorted().toList();
    }

    /** Points a model at any installed CLI; null goes back to the vendor's own. */
    public ModelPricesDto setCli(String model, String cli) {
        String id = requireModel(model);
        String chosen = cli == null || cli.isBlank() ? null : cli.strip();
        if (chosen != null && !cliOptions().contains(chosen)) {
            throw new IllegalArgumentException("CLI 没安装：" + chosen);
        }
        store.put(ModelCliSetting.key(id), chosen);
        return overview();
    }

    /** Pins a model as its tier's recommendation; false puts that tier back to the cheapest usable model. */
    public ModelPricesDto setRecommended(String model, boolean recommended) {
        String id = requireModel(model);
        Listed listedModel = listed().stream()
                .filter(l -> l.added() && l.candidate().id().equals(id))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("模型不在列表里：" + id));
        String tier = tierOf(listedModel);
        if (recommended) {
            store.put(RECOMMEND + tier, id);
        } else if (id.equals(store.all().get(RECOMMEND + tier))) {
            store.put(RECOMMEND + tier, null);
        }
        return overview();
    }

    /**
     * Turns "everything that can run" into an explicit list the admin keeps from now on. Waits until something can run,
     * so a server checking its models after a restart doesn't leave a company with nothing.
     */
    private void setUpList() {
        if (store.all().containsKey(OPEN_SET_UP)) {
            return;
        }
        List<String> runnable = listed().stream().filter(Listed::available).map(l -> l.candidate().id()).toList();
        if (runnable.isEmpty()) {
            return;
        }
        runnable.forEach(id -> store.put(OPEN + id, "on"));
        store.put(OPEN_SET_UP, "true");
    }

    /** Puts a model that can run on the company's list, switched on; {@code tier} null leaves it to its price. */
    public ModelPricesDto addModel(String model, String tier) {
        String id = requireModel(model);
        setUpList();
        if (listed().stream().noneMatch(l -> l.available() && l.candidate().id().equals(id))) {
            throw new IllegalArgumentException("Only a model that can run now can be added: " + id);
        }
        store.put(OPEN_SET_UP, "true");
        store.put(OPEN + id, "on");
        if (tier != null && !tier.isBlank()) {
            setTier(id, tier);
        }
        return overview();
    }

    /** On the company's list: "on" or "off". A removed model's row may stay behind blank (the store keeps unset as ""). */
    private static boolean onList(String value) {
        return "on".equals(value) || "off".equals(value);
    }

    /** Takes a model off the company's list: people can't use it any more; it can be added again later. */
    public ModelPricesDto removeModel(String model) {
        String id = requireModel(model);
        setUpList();
        store.put(OPEN_SET_UP, "true");
        store.put(OPEN + id, null);
        return overview();
    }

    /**
     * Adds every model the configured keys can run now, each with the tier its price gives it — one click instead of
     * adding them one at a time. Already-listed models are left as they are.
     */
    public ModelPricesDto addAllRunnable() {
        setUpList();
        ModelPricesDto view = overview();
        if (view.addable().isEmpty()) {
            return view;
        }
        store.put(OPEN_SET_UP, "true");
        view.addable().forEach(m -> store.put(OPEN + m.id(), "on"));
        return overview();
    }

    /**
     * One bulk change from the list's checkboxes: {@code enable}, {@code disable}, {@code tasks-on},
     * {@code tasks-off} or {@code remove}. Unknown actions are refused rather than guessed.
     */
    public ModelPricesDto bulk(String action, java.util.List<String> models) {
        if (models == null || models.isEmpty()) {
            throw new IllegalArgumentException("Choose at least one model");
        }
        setUpList();
        for (String raw : models) {
            String id = requireModel(raw);
            switch (action == null ? "" : action) {
                case "enable" -> {
                    if (onList(store.all().get(OPEN + id))) {
                        store.put(OPEN + id, "on");
                    }
                }
                case "disable" -> {
                    if (onList(store.all().get(OPEN + id))) {
                        store.put(OPEN + id, "off");
                    }
                }
                case "tasks-on" -> store.put(TASK_OFF + id, null);
                case "tasks-off" -> store.put(TASK_OFF + id, "true");
                case "remove" -> {
                    if (onList(store.all().get(OPEN + id))) {
                        store.put(OPEN + id, null);
                    }
                }
                default -> throw new IllegalArgumentException("Unknown bulk action: " + action);
            }
        }
        return overview();
    }

    /** Switches a model on the list on or off; off keeps it listed (with its tier and prices) but nobody uses it. */
    public ModelPricesDto setEnabled(String model, boolean on) {
        String id = requireModel(model);
        setUpList();
        if (!onList(store.all().get(OPEN + id))) {
            throw new IllegalArgumentException("Not on the company's model list: " + id);
        }
        store.put(OPEN + id, on ? "on" : "off");
        return overview();
    }

    /** Every model a chat may be switched to (all that can run now, cheapest first), and what it runs on by default. */
    public com.superagent.api.provider.ChatModelsDto chatChoices() {
        List<String> order = chatModels();
        List<com.superagent.api.provider.ChatModelsDto.Model> models = candidates().stream()
                .map(c -> new com.superagent.api.provider.ChatModelsDto.Model(c.id(), c.cli(),
                        com.superagent.cost.routing.ModelVendors.of(c.id(), c.cli()), TIERS.get(c.rank()), c.input(), c.output(),
                        com.superagent.core.chat.ReasoningEffort.levels(c.cli())))
                .toList();
        return new com.superagent.api.provider.ChatModelsDto(order.isEmpty() ? null : order.get(0), models);
    }

    /** Puts {@code model} in a tier by hand; null (or blank) goes back to the tier its price gives it. */
    public ModelPricesDto setTier(String model, String tier) {
        String id = requireModel(model);
        String t = tier == null || tier.isBlank() ? null : tier.strip();
        if (t != null && !TIERS.contains(t)) {
            throw new IllegalArgumentException("Unknown tier: " + tier + " (one of " + TIERS + ")");
        }
        store.put(TIER + id, t);
        return overview();
    }

    /**
     * Sets {@code model}'s prices by hand (a relay's own prices, say), USD per million tokens; null input/output goes
     * back to the list price.
     */
    public ModelPricesDto setPrice(String model, Double input, Double output, Double cacheRead, Double cacheWrite) {
        String id = requireModel(model);
        if (input == null || output == null) {
            store.put(MANUAL + id, null);
            return overview();
        }
        if (input < 0 || output < 0 || (cacheRead != null && cacheRead < 0) || (cacheWrite != null && cacheWrite < 0)) {
            throw new IllegalArgumentException("A price can't be negative");
        }
        store.put(MANUAL + id, input + "|" + output + "||manual|" + (cacheRead == null ? "" : cacheRead) + "|"
                + (cacheWrite == null ? "" : cacheWrite));
        return overview();
    }

    /** Lets tasks run on {@code model}, or keeps them off it (it still serves chats if it's the default model). */
    public ModelPricesDto setForTasks(String model, boolean on) {
        store.put(TASK_OFF + requireModel(model), on ? null : "true");
        return overview();
    }

    private static String requireModel(String model) {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("A model is required");
        }
        return model.strip();
    }

    /** For tests: as if every failed model's time out were up. */
    void forgetFailures() {
        failedUntil.clear();
        failedWhy.clear();
    }

    /** For tests: the prices of a directory, as if just downloaded. */
    void useCatalog(ModelCatalog catalog) {
        downloaded = catalog;
        downloadedAt = Instant.now();
    }
}
