package com.superagent.cost;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.observability.ObsStatsStore;
import com.superagent.core.routing.ModelCapability;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Proposals to change a capability profile, from what the last 30 days of tasks actually showed: a model's success
 * share among the runs that reached a verdict. A proposal is <b>pending</b> until an admin approves it; approving
 * writes the profile (bumping its version, keeping the previous one for rollback), rejecting throws it away. Nothing
 * changes by itself.
 */
@Service
public class ModelCapabilityProposals {

    private static final Logger log = LoggerFactory.getLogger(ModelCapabilityProposals.class);
    static final String KEY = "route.capability.proposals";
    static final String RELEASES = "route.capability.releases";
    /** A model needs this many verdicts in the window before its share means anything. */
    static final int MIN_RUNS = 20;
    /** A change smaller than this is noise; the profile is left alone. */
    static final double MIN_MOVE = 0.10;
    private static final Duration WINDOW = Duration.ofDays(30);

    private final SystemSettingStore store;
    private final ModelCapabilities capabilities;
    private final ObjectMapper json = new ObjectMapper();

    private com.superagent.cluster.ClusterJobService cluster; // null in tests: runs on this node

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCluster(com.superagent.cluster.ClusterJobService cluster) {
        this.cluster = cluster;
    }
    private ObsStatsStore stats; // null in tests: nothing to propose from
    private CompanyStore companies; // null in tests: no weekly run
    private ModelPriceService prices; // null in tests: no release check

    @Autowired(required = false)
    void setPrices(ModelPriceService prices) {
        this.prices = prices;
    }

    public ModelCapabilityProposals(SystemSettingStore store, ModelCapabilities capabilities) {
        this.store = store;
        this.capabilities = capabilities;
    }

    @Autowired(required = false)
    void setStats(ObsStatsStore stats) {
        this.stats = stats;
    }

    @Autowired(required = false)
    void setCompanies(CompanyStore companies) {
        this.companies = companies;
    }

    /**
     * {@code success}, {@code rework} and {@code human} are the outcome signals behind the score; {@code userAccept}
     * and {@code userEdit} are shown beside them, never folded into the score.
     */
    public record Proposal(String id, String model, String tag, double score, int runs, double confidence,
                           String source, String status, Instant createdAt, int success, int rework, int human,
                           int userAccept, int userEdit) {
        public static final String PENDING = "PENDING", APPROVED = "APPROVED", REJECTED = "REJECTED";

        Proposal withStatus(String next) {
            return new Proposal(id, model, tag, score, runs, confidence, source, next, createdAt, success, rework, human,
                    userAccept, userEdit);
        }
    }

    /** Monday morning, per company: what the last month says about the models' scores. */
    @Scheduled(cron = "${superagent.routing.proposals-cron:0 30 3 * * MON}")
    public void weekly() {
        if (companies == null || stats == null) {
            return;
        }
        com.superagent.cluster.ClusterJobs.run(cluster, "job:model-proposals", Duration.ofMinutes(10), this::weeklyOnce);
    }

    private void weeklyOnce() {
        for (Company company : companies.list()) {
            try {
                TenantContext.run(company.id(), () -> {
                    generate();
                    if (prices != null) {
                        checkReleases(prices);
                    }
                });
            } catch (RuntimeException e) {
                log.warn("capability proposals for company {} failed: {}", company.id(), e.getMessage());
            }
        }
    }

    public List<Proposal> list() {
        return readAll().stream().filter(p -> Proposal.PENDING.equals(p.status())).toList();
    }

    /** Every pending proposal the window supports, new ones only; an unchanged score proposes nothing. */
    public List<Proposal> generate() {
        if (stats == null) {
            return List.of();
        }
        Instant now = Instant.now();
        Instant from = now.minus(WINDOW);
        // (model, tag) -> [success, reaches a verdict, rework, human, user accept, user edit]
        record Work(String model, String tag) {
        }
        Map<Work, int[]> byWork = new LinkedHashMap<>();
        for (ObsStatsStore.QualityRow q : stats.quality(from, now, true)) {
            if (q.model() == null || q.model().isBlank()) {
                continue;
            }
            String tag = q.flow() == null ? null : q.flow().strip();
            if (tag == null || !ModelCapability.TAGS.contains(tag)) {
                continue;
            }
            int[] n = byWork.computeIfAbsent(new Work(q.model(), tag), k -> new int[6]);
            if (com.superagent.core.observability.QualityType.SUCCESS.name().equals(q.type())) {
                n[0] += q.count();
                n[1] += q.count();
            } else if (com.superagent.core.observability.QualityType.REWORK.name().equals(q.type())
                    || com.superagent.core.observability.QualityType.HUMAN_INTERVENTION.name().equals(q.type())) {
                n[1] += q.count();
                if (com.superagent.core.observability.QualityType.REWORK.name().equals(q.type())) {
                    n[2] += q.count();
                } else {
                    n[3] += q.count();
                }
            } else if (com.superagent.core.observability.QualityType.USER_ACCEPT.name().equals(q.type())) {
                n[4] += q.count();
            } else if (com.superagent.core.observability.QualityType.USER_EDIT.name().equals(q.type())) {
                n[5] += q.count();
            }
        }
        List<Proposal> all = new ArrayList<>(readAll());
        List<Proposal> created = new ArrayList<>();
        byWork.forEach((work, n) -> {
            if (n[1] < MIN_RUNS) {
                return;
            }
            String model = work.model();
            String tag = work.tag();
            double score = Math.round((double) n[0] / n[1] * 100) / 100.0;
            double current = capabilities.get(model).map(c -> c.scores().getOrDefault(tag, 0.5)).orElse(0.5);
            if (Math.abs(score - current) < MIN_MOVE) {
                return;
            }
            boolean already = all.stream().anyMatch(p -> Proposal.PENDING.equals(p.status())
                    && p.model().equals(model) && p.tag().equals(tag) && Math.abs(p.score() - score) < 0.01);
            if (already) {
                return;
            }
            Proposal p = new Proposal(UUID.randomUUID().toString(), model, tag, score, n[1],
                    Math.min(1, n[1] / 100.0), "近 30 天任务结果", Proposal.PENDING, now, n[0], n[2], n[3], n[4], n[5]);
            all.add(p);
            created.add(p);
        });
        writeAll(all);
        return created;
    }

    /**
     * A new version of a model is a different model: what the company rated the old one no longer holds. Every
     * changed model that has a profile gets a proposal to re-confirm it (the scores carried over, version bumped on
     * approval) — the point is that someone looks, not that the numbers change.
     */
    public List<Proposal> checkReleases(ModelPriceService prices) {
        Map<String, String> before = parseReleases(store.all().get(RELEASES));
        Map<String, String> now = prices.releases();
        List<Proposal> all = new ArrayList<>(readAll());
        List<Proposal> created = new ArrayList<>();
        Map<String, String> next = new LinkedHashMap<>();
        now.forEach((model, release) -> {
            next.put(model, release);
            String was = before.get(model);
            if (was == null || was.equals(release)) {
                return;
            }
            ModelCapability profile = capabilities.get(model).orElse(null);
            if (profile == null) {
                return;
            }
            for (String tag : profile.scores().keySet()) {
                double score = profile.scores().get(tag);
                boolean already = all.stream().anyMatch(p -> Proposal.PENDING.equals(p.status())
                        && p.model().equals(model) && p.tag().equals(tag)
                        && p.source().startsWith("模型发版"));
                if (already) {
                    continue;
                }
                Proposal p = new Proposal(UUID.randomUUID().toString(), model, tag, score, 0, 0,
                        "模型发版：" + was + " → " + release, Proposal.PENDING, Instant.now(), 0, 0, 0, 0, 0);
                all.add(p);
                created.add(p);
            }
        });
        writeAll(all);
        store.put(RELEASES, encodeReleases(next));
        return created;
    }

    private Map<String, String> parseReleases(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String line : text.split("\\n")) {
            String[] parts = line.split("\\|", -1);
            if (parts.length == 2 && !parts[1].isBlank()) {
                out.put(parts[0], parts[1]);
            }
        }
        return out;
    }

    private static String encodeReleases(Map<String, String> releases) {
        StringBuilder sb = new StringBuilder();
        releases.forEach((model, release) -> sb.append(model).append('|').append(release).append('\n'));
        return sb.toString().strip();
    }

    /** Writes the proposed score into the profile (bumping its version, keeping the previous one), and closes it. */
    public Optional<Proposal> approve(String id) {
        List<Proposal> all = new ArrayList<>(readAll());
        for (int i = 0; i < all.size(); i++) {
            Proposal p = all.get(i);
            if (!p.id().equals(id) || !Proposal.PENDING.equals(p.status())) {
                continue;
            }
            ModelCapability current = capabilities.get(p.model()).orElse(null);
            Map<String, Double> scores = new LinkedHashMap<>();
            if (current != null) {
                scores.putAll(current.scores());
            }
            scores.put(p.tag(), p.score());
            capabilities.update(p.model(), scores,
                    current == null ? List.of() : List.copyOf(current.modalities()),
                    current == null ? null : current.maxContextTokens(), current == null ? "" : current.note(),
                    "提案通过（" + p.source() + "）", p.confidence(), null,
                    Instant.now().plus(java.time.Duration.ofDays(90)));
            Proposal done = p.withStatus(Proposal.APPROVED);
            all.set(i, done);
            writeAll(all);
            return Optional.of(done);
        }
        return Optional.empty();
    }

    public Optional<Proposal> reject(String id) {
        List<Proposal> all = new ArrayList<>(readAll());
        for (int i = 0; i < all.size(); i++) {
            Proposal p = all.get(i);
            if (!p.id().equals(id) || !Proposal.PENDING.equals(p.status())) {
                continue;
            }
            Proposal done = p.withStatus(Proposal.REJECTED);
            all.set(i, done);
            writeAll(all);
            return Optional.of(done);
        }
        return Optional.empty();
    }

    private List<Proposal> readAll() {
        String text = store.all().get(KEY);
        List<Proposal> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        try {
            for (var node : json.readTree(text)) {
                out.add(new Proposal(node.path("id").asText(""), node.path("model").asText(""),
                        node.path("tag").asText(""), node.path("score").asDouble(), node.path("runs").asInt(),
                        node.path("confidence").asDouble(), node.path("source").asText(""),
                        node.path("status").asText(Proposal.PENDING),
                        Instant.ofEpochMilli(node.path("createdAt").asLong(0)),
                        node.path("success").asInt(0), node.path("rework").asInt(0), node.path("human").asInt(0),
                        node.path("userAccept").asInt(0), node.path("userEdit").asInt(0)));
            }
        } catch (Exception e) {
            log.warn("skipping malformed capability proposals: {}", e.getMessage());
        }
        return out;
    }

    private void writeAll(List<Proposal> all) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Proposal p : all) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", p.id());
            row.put("model", p.model());
            row.put("tag", p.tag());
            row.put("score", p.score());
            row.put("runs", p.runs());
            row.put("confidence", p.confidence());
            row.put("source", p.source());
            row.put("status", p.status());
            row.put("createdAt", p.createdAt().toEpochMilli());
            row.put("success", p.success());
            row.put("rework", p.rework());
            row.put("human", p.human());
            row.put("userAccept", p.userAccept());
            row.put("userEdit", p.userEdit());
            rows.add(row);
        }
        try {
            store.put(KEY, json.writeValueAsString(rows));
        } catch (Exception e) {
            throw new IllegalStateException("提案保存失败：" + e.getMessage(), e);
        }
    }
}
