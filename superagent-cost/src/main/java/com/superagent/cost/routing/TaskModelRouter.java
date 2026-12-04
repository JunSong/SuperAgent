package com.superagent.cost.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskModelChoice;
import com.superagent.core.task.TaskModelSelector;
import com.superagent.core.usage.UsageContext;
import com.superagent.cost.ModelPriceService;
import com.superagent.cost.ModelPriceService.Candidate;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Picks each task's model before it runs: the cheapest one able to do the job well, within the tier its difficulty
 * calls for (easy basic, medium standard, hard advanced; see {@link ModelPriceService#TIERS}). The admin's default model
 * (the one conversations run on) reads the task and the models tasks may use, with their tiers and prices, judges the
 * difficulty and picks in that tier; what it knows of those models fills the gap we have — prices are known here,
 * ability isn't. If it can't answer, the dearest other models try; if none can, the task runs on the default model and
 * the record says why.
 *
 * <p>When a task fails it moves up a tier, to the cheapest model there, and starts over; from the top tier, to the
 * default model if it hasn't run on it yet. The outcome stays in hand, and the cost only rises as far as it must.
 *
 * <p>When the admin holds tasks to fixed models, every task (plain, complex, subtask, automation) skips judging: it
 * starts on the cheapest of them and moves up through them on failure. When none is left, the choice says the task
 * fails, and why; it never falls back to a model outside the set.
 */
@Service
public class TaskModelRouter implements TaskModelSelector {

    private static final Logger log = LoggerFactory.getLogger(TaskModelRouter.class);
    /** How many models try to judge before giving up on judging. */
    private static final int JUDGES = 3;
    private static final long JUDGE_SECONDS = 180;
    private static final int BRIEF_CHARS = 4000;
    /** In tier order: easy is matched to the basic tier, medium to standard, hard to advanced. */
    private static final List<String> DIFFICULTIES = List.of("easy", "medium", "hard");
    private static final java.util.Map<String, String> TIER_NAMES = java.util.Map.of(
            ModelPriceService.BASIC, "普通", ModelPriceService.STANDARD, "标准", ModelPriceService.ADVANCED, "高级");

    private final ModelPriceService prices;
    private final SettingsService settings;
    private final ModelCall call;
    private final ObjectMapper json = new ObjectMapper();

    /** The kinds plugins bring: how the judge should think of a task of each (a coding task changes code and runs commands). */
    private java.util.Map<String, String> hints = java.util.Map.of();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKinds(java.util.List<com.superagent.plugin.api.TaskKindPlugin> kinds) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        kinds.stream().filter(k -> k.modelHint() != null).forEach(k -> out.put(k.kind(), k.modelHint()));
        this.hints = out;
    }

    public TaskModelRouter(ModelPriceService prices, SettingsService settings, ModelCall call) {
        this.prices = prices;
        this.settings = settings;
        this.call = call;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public Optional<TaskModelChoice> choose(Task task) {
        List<String> fixed = settings.taskFixedModels();
        if (!fixed.isEmpty()) {
            return Optional.of(fixedStart(task, fixed, "不判断难度，"));
        }
        List<Candidate> all = prices.candidates();
        List<Candidate> forTasks = all.stream().filter(Candidate::forTasks).toList();
        if (forTasks.isEmpty()) {
            return Optional.empty();
        }
        String listed = describe(forTasks);
        Candidate fallback = defaultFor(forTasks);
        List<String> problems = new ArrayList<>();
        for (Candidate judge : judges(all)) {
            try {
                // Choosing a task's model is part of the task: on its creator, under the task.
                String answer = call.ask(judge.id(), prompt(task, listed, hints.get(task.flow())), JUDGE_SECONDS, new UsageContext(task.createdBy(),
                        UsageContext.SOURCE_MODEL_CHOICE, null, task.id(), null, null));
                return Optional.of(verdict(task, forTasks, fallback, listed, judge.id(), answer));
            } catch (RuntimeException e) {
                log.warn("{} couldn't judge task {}: {}", judge.id(), task.id(), e.getMessage());
                problems.add(judge.id() + "：" + clip(e.getMessage(), 200));
            }
        }
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_FALLBACK, null, fallback.tier(), fallback.id(),
                fallback.cli(), null, listed, "没能判断这个任务（" + (problems.isEmpty() ? "没有可用来判断的模型" : String.join("；", problems))
                + "），用" + (fallback.id().equals(defaultModel()) ? "默认模型 " : "最贵的 ") + fallback.id() + "。", Instant.now()));
    }

    @Override
    public Optional<TaskModelChoice> escalate(Task task, String failure) {
        List<String> fixed = settings.taskFixedModels();
        if (!fixed.isEmpty()) {
            return Optional.of(fixedNext(task, fixed, failure));
        }
        List<Candidate> forTasks = prices.candidates().stream().filter(Candidate::forTasks).toList();
        Candidate top = defaultFor(forTasks);
        if (top == null || top.id().equals(task.model())) {
            return Optional.empty(); // already on the default model: nothing further up to try
        }
        Candidate current = forTasks.stream().filter(c -> c.id().equals(task.model())).findFirst().orElse(null);
        // The cheapest of the next tier up that has a model; from the top tier (or a model tasks can't use any more),
        // the default model.
        int rank = current == null ? ModelPriceService.TIERS.size() : current.rank();
        Candidate next = forTasks.stream().filter(c -> c.rank() > rank)
                .min(Comparator.comparingInt(Candidate::rank).thenComparingDouble(Candidate::blended))
                .orElse(current == null || top.rank() >= rank ? top : null); // never down to a weaker tier
        if (next == null || next.id().equals(task.model())) {
            return Optional.empty();
        }
        String why = next.rank() > rank ? "升到" + tierName(next) + "档，换这一档最便宜的 " + next.id()
                : "已在最高档，换" + (next.id().equals(defaultModel()) ? "默认模型 " : "最贵的 ") + next.id();
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_ESCALATION, null, next.tier(), next.id(),
                next.cli(), null, describe(forTasks), "在 " + task.model() + " 上失败：" + clip(failure, 300)
                + "。" + why + (next.id().equals(top.id()) ? "（再失败就不再换）" : "") + "，重新执行。", Instant.now()));
    }

    @Override
    public Optional<TaskModelChoice> strongest(Task task) {
        List<String> fixed = settings.taskFixedModels();
        if (!fixed.isEmpty()) {
            return Optional.of(fixedStart(task, fixed, "拆子任务的任务也不另选更强的模型，"));
        }
        List<Candidate> forTasks = prices.candidates().stream().filter(Candidate::forTasks).toList();
        Candidate top = defaultFor(forTasks);
        if (top == null) {
            return Optional.empty();
        }
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_DEFAULT, "hard", top.tier(), top.id(), top.cli(),
                null, describe(forTasks), "拆子任务的任务：拆分和最后汇总决定整体质量，不按难度省钱，直接用"
                + (top.id().equals(defaultModel()) ? "默认模型 " : "最贵的 ") + top.id() + "；子任务各自按难度选最便宜够用的模型。",
                Instant.now()));
    }

    @Override
    public Optional<TaskModelChoice> reviewer(Task task, ReviewPurpose purpose, java.util.Set<String> runnableClis) {
        List<String> fixed = settings.taskFixedModels();
        List<Candidate> pool = (fixed.isEmpty() ? prices.candidates().stream().filter(Candidate::forTasks).toList() : usable(fixed))
                .stream().filter(c -> runnableClis == null || runnableClis.contains(c.cli())).toList();
        String within = fixed.isEmpty() ? "用于任务的模型" : "固定模型";
        String own = task.model();
        String doer = purpose == ReviewPurpose.REVIEW ? "开发" : "执行";
        List<Candidate> others = pool.stream().filter(c -> !c.id().equals(own)).toList();
        if (others.isEmpty()) {
            Candidate self = pool.stream().filter(c -> c.id().equals(own)).findFirst().orElse(null);
            if (self == null && own == null) {
                return Optional.empty();
            }
            String cli = self != null ? self.cli() : task.agentType() == null ? null : task.agentType().cliName();
            return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_REVIEWER, null, null, own, cli, null,
                    describe(pool), (purpose == ReviewPurpose.REVIEW ? "审查和验收" : "独立检查") + "：" + within
                    + "里只有这一个模型 " + own + "，只能用它，开新会话" + (purpose == ReviewPurpose.REVIEW ? "审查" : "检查")
                    + "（不带" + doer + "过程）。", Instant.now()));
        }
        Candidate pick;
        String why;
        if (purpose == ReviewPurpose.CHECK) {
            pick = others.get(0); // cheapest first
            why = "独立检查：核对产出比做事容易，在" + within + "里排除执行模型 " + own + " 后选最便宜的 " + pick.id() + "。";
        } else {
            String vendor = ModelVendors.of(own, task.agentType() == null ? null : task.agentType().cliName());
            List<Candidate> elsewhere = others.stream().filter(c -> !ModelVendors.of(c.id(), c.cli()).equals(vendor)).toList();
            List<Candidate> vetted = elsewhere.isEmpty() ? others : elsewhere;
            // At least the standard tier, and never weaker than the model that wrote the code — but not the dearest
            // model in the catalogue either: the strongest of that very tier, so a standard task is not reviewed on a
            // premium model, and an advanced one still gets an advanced reviewer.
            int ownRank = pool.stream().filter(c -> c.id().equals(own)).mapToInt(Candidate::rank).findFirst().orElse(0);
            int need = Math.max(ModelPriceService.TIERS.indexOf(ModelPriceService.STANDARD), ownRank);
            List<Candidate> fitting = vetted.stream().filter(c -> c.rank() >= need).toList();
            if (fitting.isEmpty()) {
                fitting = vetted; // nothing that strong can run here: the strongest there is
            }
            int at = fitting.stream().mapToInt(Candidate::rank).min().orElse(0);
            pick = strongest(fitting.stream().filter(c -> c.rank() == at).toList());
            why = "审查和验收：要换一个模型看代码，在" + within + "里排除开发模型 " + own + "，"
                    + (elsewhere.isEmpty() ? "没有其他厂商的模型，在同厂商（" + vendor + "）的其余模型里"
                    : "优先其他厂商（开发模型是 " + vendor + " 的），在 " + ModelVendors.of(pick.id(), pick.cli()) + " 等其他厂商的模型里")
                    + "按「不低于标准档、也不低于开发模型所在档」的要求，在" + tierName(pick) + "档里选能力最强（按价格最贵）的 "
                    + pick.id() + "。";
        }
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_REVIEWER, null, null, pick.id(), pick.cli(),
                null, describe(pool), why, Instant.now()));
    }

    @Override
    public Optional<TaskModelChoice> planner(Task task, java.util.Set<String> runnableClis) {
        List<String> fixed = settings.taskFixedModels();
        List<Candidate> pool = (fixed.isEmpty() ? prices.candidates().stream().filter(Candidate::forTasks).toList() : usable(fixed))
                .stream().filter(c -> runnableClis == null || runnableClis.contains(c.cli())).toList();
        Candidate own = pool.stream().filter(c -> c.id().equals(task.model())).findFirst().orElse(null);
        // Standard tier: good enough to read code and write a checkable spec, and cheap — the cheapest such model that
        // is cheaper than the task's own (below it, the spec gets sloppy and the developer pays for it twice).
        Candidate pick = pool.stream()
                .filter(c -> ModelPriceService.STANDARD.equals(c.tier()) && c.priced())
                .filter(c -> own == null || !own.priced() || c.blended() < own.blended())
                .min(Comparator.comparingDouble(Candidate::blended)).orElse(null);
        if (pick == null) {
            return Optional.empty(); // the task's own model writes the spec, as before
        }
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_DEFAULT, null, "standard", pick.id(),
                pick.cli(), null, describe(pool), "规格用便宜模型写：规格靠读代码和列标准，不写产品，"
                + "在用于任务的模型里选标准档中比 " + (own == null ? "任务模型" : own.id()) + " 便宜的 " + pick.id()
                + "，开发仍跑在任务自己的模型上。", Instant.now()));
    }

    @Override
    public Optional<TaskModelChoice> fixer(Task task, java.util.Set<String> runnableClis) {
        List<String> fixed = settings.taskFixedModels();
        List<Candidate> pool = (fixed.isEmpty() ? prices.candidates().stream().filter(Candidate::forTasks).toList() : usable(fixed))
                .stream().filter(c -> runnableClis == null || runnableClis.contains(c.cli())).toList();
        Candidate own = pool.stream().filter(c -> c.id().equals(task.model())).findFirst().orElse(null);
        // The cheapest model of the standard tier, and cheaper than the task's own: a failing command says where to
        // look, so fixing is narrower than developing. Below the standard tier a fix round starts guessing, and the
        // failed checks cost more than the model saved.
        Candidate pick = pool.stream()
                .filter(c -> ModelPriceService.STANDARD.equals(c.tier()) && c.priced())
                .filter(c -> own == null || !own.priced() || c.blended() < own.blended())
                .min(Comparator.comparingDouble(Candidate::blended)).orElse(null);
        if (pick == null) {
            return Optional.empty(); // the task's own model fixes, as before
        }
        return Optional.of(new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_REVIEWER, null, "standard", pick.id(),
                pick.cli(), null, describe(pool), "验证失败后的修复用便宜模型：失败命令已经指到文件和行，修的范围比开发窄，"
                + "在用于任务的模型里选标准档中比 " + (own == null ? "任务模型" : own.id()) + " 便宜的 " + pick.id()
                + "；几轮修不好再换回任务自己的模型。", Instant.now()));
    }

    /** The dearest priced one (price as the stand-in for ability); unpriced ones only when none is priced. */    private static Candidate strongest(List<Candidate> pool) {
        return pool.stream().filter(Candidate::priced).max(Comparator.comparingDouble(Candidate::blended))
                .orElse(pool.get(pool.size() - 1));
    }

    // --- fixed models ---

    /** The fixed models that can run now and that tasks may use, cheapest first (unpriced last). */
    private List<Candidate> usable(List<String> fixed) {
        return prices.candidates().stream().filter(c -> c.forTasks() && fixed.contains(c.id())).toList();
    }

    private TaskModelChoice fixedStart(Task task, List<String> fixed, String how) {
        List<Candidate> usable = usable(fixed);
        if (usable.isEmpty()) {
            return refuse(task, fixed, "固定模型（" + String.join("、", fixed) + "）现在都用不了：没通过可用性检查，"
                    + "或在「模型价格」里关掉了「用于任务」。任务不改用其他模型，直接失败。");
        }
        Candidate first = usable.get(0);
        return new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_FIXED, null, null, first.id(), first.cli(), null,
                describe(usable), "系统设置开启了任务固定模型：" + how + "从固定模型里最便宜的 " + first.id()
                + " 开始，失败再按价格换下一个。" + skipped(fixed, usable), Instant.now());
    }

    private TaskModelChoice fixedNext(Task task, List<String> fixed, String failure) {
        List<Candidate> usable = usable(fixed);
        int at = -1;
        for (int i = 0; i < usable.size(); i++) {
            if (usable.get(i).id().equals(task.model())) {
                at = i;
            }
        }
        String failed = "在 " + task.model() + " 上失败：" + clip(failure, 300) + "。";
        if (at + 1 >= usable.size()) {
            return refuse(task, fixed, failed + "固定模型里没有更贵的可以换了（" + String.join("、", fixed)
                    + "），任务失败，不改用其他模型。");
        }
        Candidate next = usable.get(at + 1);
        return new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_FIXED, null, null, next.id(), next.cli(), null,
                describe(usable), failed + "换固定模型里下一个更贵的 " + next.id()
                + (at + 2 == usable.size() ? "（最后一个，再失败任务就失败）" : "") + " 重新执行。", Instant.now());
    }

    private TaskModelChoice refuse(Task task, List<String> fixed, String why) {
        return new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_FIXED, null, null, null, null, null,
                String.join("\n", fixed), why, Instant.now());
    }

    private static String skipped(List<String> fixed, List<Candidate> usable) {
        List<String> out = fixed.stream().filter(id -> usable.stream().noneMatch(c -> c.id().equals(id))).toList();
        return out.isEmpty() ? "" : "（" + String.join("、", out) + " 现在用不了，跳过。）";
    }

    // --- judging ---

    private String defaultModel() {
        return settings.agentDefaultModel();
    }

    /** The default model when tasks may use it; else the dearest that tasks may use. */
    private Candidate defaultFor(List<Candidate> forTasks) {
        String model = defaultModel();
        return forTasks.stream().filter(c -> c.id().equals(model)).findFirst()
                .orElseGet(() -> forTasks.stream().filter(Candidate::priced).max(Comparator.comparingDouble(Candidate::blended))
                        .orElse(forTasks.isEmpty() ? null : forTasks.get(forTasks.size() - 1)));
    }

    /** What conversations run on (the default model, or its stand-in), then the dearest others. */
    private List<Candidate> judges(List<Candidate> all) {
        List<Candidate> out = new ArrayList<>();
        for (String m : prices.chatModels()) {
            all.stream().filter(c -> c.id().equals(m)).findFirst().filter(c -> !out.contains(c)).ifPresent(out::add);
            if (out.size() >= JUDGES) {
                return out;
            }
        }
        all.stream().filter(Candidate::priced).sorted(Comparator.comparingDouble(Candidate::blended).reversed())
                .filter(c -> !out.contains(c)).limit(Math.max(0, JUDGES - out.size())).forEach(out::add);
        return out;
    }

    static String prompt(Task task, String listed) {
        return prompt(task, listed, null);
    }

    /** {@code hint}: how the task's kind should be thought of (its plugin's), null for an ordinary task. */
    static String prompt(Task task, String listed, String hint) {
        String kind = hint == null ? "通用任务" : hint;
        String brief = task.brief() == null ? "" : task.brief();
        return """
                你在为一个即将执行的任务选模型。目标：在保证能做好的前提下，尽量便宜——成本是核心诉求。

                ## 任务
                标题：%s
                类型：%s
                说明：
                %s

                ## 现在能用的模型（分三档：普通 / 标准 / 高级；价格是每百万 token 的美元价，输入 / 输出，从便宜到贵）
                %s

                ## 怎么选
                1. 先判断难度：easy（简单整理、改写、格式转换、照着做的小活）、medium（要理解和组织的常规工作：写文档、一般分析、小范围改代码）、hard（复杂推理、大范围改代码、调研要求高、出错代价大）。
                2. 难度只用来判断要怎么做：easy 一般普通档就够，medium 一般标准档，hard 可能需要高级档；这不是硬规定，                只要你有把握做好，选更便宜的那档更好。在全部模型里选一个**能做好这件事的最便宜的模型**。
                3. 只能选列表里的模型，写它的完整 id。

                只输出一个 JSON，不要别的内容：
                {"difficulty": "easy|medium|hard", "model": "<模型 id>", "reason": "<一两句话：难在哪里、为什么这个模型够用又便宜>"}
                """.formatted(task.title(), kind, clip(brief, BRIEF_CHARS), listed);
    }

    /**
     * The judge's answer as a choice. Its model, when tasks can use it, is used as it stands whatever tier the difficulty
     * suggests: the judge saw the task, and hard tasks have the verify and review gates plus escalation to catch a model
     * that turns out too weak. Only a model that can't run tasks is replaced by the cheapest of the difficulty's tier.
     */
    TaskModelChoice verdict(Task task, List<Candidate> forTasks, Candidate fallback, String listed, String judge, String answer) {
        JsonNode node = parse(answer);
        String difficulty = node.path("difficulty").asText("").strip().toLowerCase(Locale.ROOT);
        if (!DIFFICULTIES.contains(difficulty)) {
            throw new IllegalStateException("答案里没有可用的难度：" + clip(answer, 200));
        }
        String reason = node.path("reason").asText("").strip();
        String named = node.path("model").asText("").strip();
        Candidate pick = forTasks.stream().filter(c -> c.id().equals(named)).findFirst().orElse(null);
        if (pick == null) {
            List<Candidate> tier = tierFor(forTasks, DIFFICULTIES.indexOf(difficulty));
            pick = tier.isEmpty() ? fallback : tier.get(0);
            reason = (reason.isEmpty() ? "" : reason + " ") + "（它选的「" + named + "」任务用不了，按难度 " + difficulty
                    + " 改用" + tierName(pick) + "档最便宜的 " + pick.id() + "。）";
        }
        return new TaskModelChoice(task.id(), 0, TaskModelChoice.BY_JUDGE, difficulty, pick.tier(), pick.id(), pick.cli(), judge,
                listed, reason, Instant.now());
    }

    /**
     * The models of tier {@code rank} (0 basic … 2 advanced), cheapest first; when it has none, the nearest tier that
     * has, up first (a harder tier can do an easier job, not the other way round).
     */
    static List<Candidate> tierFor(List<Candidate> forTasks, int rank) {
        java.util.function.IntFunction<List<Candidate>> at = r -> forTasks.stream().filter(c -> c.rank() == r)
                .sorted(Comparator.comparingDouble(Candidate::blended).thenComparing(Candidate::id)).toList();
        for (int r = rank; r < ModelPriceService.TIERS.size(); r++) {
            if (!at.apply(r).isEmpty()) {
                return at.apply(r);
            }
        }
        for (int r = rank - 1; r >= 0; r--) {
            if (!at.apply(r).isEmpty()) {
                return at.apply(r);
            }
        }
        return List.of();
    }

    private static String tierName(Candidate c) {
        return TIER_NAMES.getOrDefault(ModelPriceService.TIERS.get(c.rank()), "标准");
    }

    private JsonNode parse(String answer) {
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("答案不是 JSON：" + clip(answer, 200));
        }
        try {
            return json.readTree(answer.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalStateException("答案不是 JSON：" + clip(answer, 200));
        }
    }

    /** The models tasks may use, by tier (basic first), each tier cheapest first. */
    static String describe(List<Candidate> candidates) {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < ModelPriceService.TIERS.size(); r++) {
            int rank = r;
            List<Candidate> tier = candidates.stream().filter(c -> c.rank() == rank).toList();
            if (tier.isEmpty()) {
                continue;
            }
            sb.append(TIER_NAMES.get(ModelPriceService.TIERS.get(r))).append("档：\n");
            for (Candidate c : tier) {
                sb.append("- ").append(c.id()).append(" | ")
                        .append(c.priced() ? "$" + price(c.input()) + " / $" + price(c.output()) : "价格未知")
                        .append(c.released() == null ? "" : " | 发布 " + c.released())
                        .append(" | ").append(c.cli()).append("\n");
            }
        }
        return sb.toString().stripTrailing();
    }

    private static String price(Double p) {
        return p == null ? "?" : (p == Math.floor(p) ? String.valueOf(p.longValue()) : String.valueOf(p));
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
