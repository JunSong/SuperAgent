package com.superagent.platform.settings;

import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.provider.ProviderService;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.util.Map;

/** Reads and writes the platform-wide defaults that apply to every user. */
@Service
public class SettingsService {

    static final String AGENT_DEFAULT_MODEL = "agent.default-model";
    static final String COMPANY_NAME = "company.name";
    static final String COMPANY_SHORT_NAME = "company.short-name";
    public static final String PUBLIC_URL = "app.public-url";
    static final String BACKUP_MODELS = "agent.backup-models";
    static final String TASK_FIXED_ON = "task.fixed-models.on";
    static final String TASK_FIXED_MODELS = "task.fixed-models";
    static final String CHAT_TURN_MAX_TOOL_CALLS = "chat.turn.max-tool-calls";
    static final String CHAT_TURN_MAX_MINUTES = "chat.turn.max-minutes";
    static final String REQUIREMENT_CHILD_CONCURRENCY_LIMIT = "requirement.child-concurrency-limit";
    public static final int DEFAULT_REQUIREMENT_CHILD_CONCURRENCY_LIMIT = 2;
    public static final int MIN_REQUIREMENT_CHILD_CONCURRENCY_LIMIT = 1;
    public static final int MAX_REQUIREMENT_CHILD_CONCURRENCY_LIMIT = 5;
    /**
     * An agent's chat is for talking things over; work that takes longer belongs in a task. Its other members wait
     * while a reply runs, so a reply is held to this by default.
     */
    public static final int DEFAULT_CHAT_TURN_MAX_MINUTES = 10;
    static final String USER_MONTHLY_QUOTA = "quota.user.monthly-usd";
    /** Each person's monthly quota (USD) until an admin sets another; 0 = no limit. */
    public static final double DEFAULT_USER_MONTHLY_QUOTA = 500;
    static final String DOC_STYLE_ON = "doc-style.on", DOC_STYLE_TEXT = "doc-style.text";
    /** The same key the CodeBuddy runner and probe read. */
    static final String CODEBUDDY_INTERNET_ENV = "codebuddy.internet-environment";
    private static final java.util.Set<String> CODEBUDDY_INTERNET_ENVS =
            java.util.Set.of("internal", "public", "ioa", "cloudhosted", "selfhosted");
    /** No cap unless an admin sets one: a long reply finished beats one stopped halfway. */
    public static final int DEFAULT_CHAT_TURN_MAX_TOOL_CALLS = 0;
    static final String DISPLAY_CURRENCY = "usage.display-currency";
    static final String CNY_RATE = "usage.cny-rate";
    static final String QODER_CREDIT_CNY = "usage.qoder-credit-cny";
    static final String COMPANY_TIMEZONE = "company.timezone";
    static final String SECURITY_RETENTION_DAYS = "security.retention-days";
    static final String SPEND_ANOMALY_FACTOR = "security.spend-anomaly-factor";
    static final String SPEND_ANOMALY_MIN_USD = "security.spend-anomaly-min-usd";
    static final String STEP_BUDGET_USD = "security.step-budget-usd";
    static final String STEP_BUDGET_MINUTES = "security.step-budget-minutes";
    static final String STEP_BUDGET_TOOL_CALLS = "security.step-budget-tool-calls";
    public static final double MAX_STEP_BUDGET_USD = 10_000;
    public static final int MAX_STEP_BUDGET_MINUTES = 1440;
    public static final int MAX_STEP_BUDGET_TOOL_CALLS = 100_000;
    public static final int DEFAULT_SECURITY_RETENTION_DAYS = 180;
    public static final double DEFAULT_SPEND_ANOMALY_FACTOR = 3;
    public static final double DEFAULT_SPEND_ANOMALY_MIN_USD = 20;
    public static final String USD = "USD", CNY = "CNY";
    public static final java.math.BigDecimal DEFAULT_CNY_RATE = new java.math.BigDecimal("7.2");

    private final SystemSettingStore store;
    private final ProviderService providerService;

    // Deploy-wide defaults for these company settings; a value the company saved always wins.
    @org.springframework.beans.factory.annotation.Value("${superagent.quota.default-user-monthly-usd:500}")
    private double defaultUserMonthlyQuota = DEFAULT_USER_MONTHLY_QUOTA;
    @org.springframework.beans.factory.annotation.Value("${superagent.usage.default-display-currency:USD}")
    private String defaultDisplayCurrency = USD;
    @org.springframework.beans.factory.annotation.Value("${superagent.usage.default-cny-rate:7.2}")
    private java.math.BigDecimal defaultCnyRate = DEFAULT_CNY_RATE;
    @org.springframework.beans.factory.annotation.Value("${superagent.inbox.retention-days:30}")
    private int defaultRetentionDays = com.superagent.core.inbox.InboxSettings.DEFAULT_RETENTION_DAYS;
    @org.springframework.beans.factory.annotation.Value("${superagent.inbox.cluster-retention-days:180}")
    private int defaultClusterRetentionDays = com.superagent.core.inbox.InboxSettings.DEFAULT_CLUSTER_RETENTION_DAYS;
    @org.springframework.beans.factory.annotation.Value("${superagent.inbox.notification-retention-days:90}")
    private int defaultNotificationRetentionDays =
            com.superagent.core.inbox.InboxSettings.DEFAULT_NOTIFICATION_RETENTION_DAYS;

    public SettingsService(SystemSettingStore store, ProviderService providerService) {
        this.store = store;
        this.providerService = providerService;
    }

    private AuditService audit; // null in tests: nothing is logged

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(AuditService audit) {
        this.audit = audit;
    }

    private com.superagent.core.tenant.CompanyStore companies; // null in tests: no fallback name

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCompanies(com.superagent.core.tenant.CompanyStore companies) {
        this.companies = companies;
    }

    /** The company's name: as an admin set it here, else the name it was registered with. */
    private String companyName(Map<String, String> all) {
        String set = trimToNull(all.get(COMPANY_NAME));
        if (set != null || companies == null) {
            return set;
        }
        return companies.find(com.superagent.core.tenant.TenantContext.require())
                .map(com.superagent.core.tenant.Company::name).map(SettingsService::trimToNull).orElse(null);
    }

    /** A raw setting by key (null: not set), for a feature that reads one key without a typed DTO. */
    public String setting(String key) {
        return key == null ? null : store.all().get(key);
    }

    public SystemSettingsDto get() {
        Map<String, String> all = store.all();
        return new SystemSettingsDto(trimToNull(all.get(AGENT_DEFAULT_MODEL)), companyName(all),
                trimToNull(all.get(COMPANY_SHORT_NAME)), trimToNull(all.get(PUBLIC_URL)), list(all, BACKUP_MODELS),
                "true".equals(all.get(TASK_FIXED_ON)), list(all, TASK_FIXED_MODELS),
                trimToNull(all.get(CODEBUDDY_INTERNET_ENV)) == null ? "internal" : all.get(CODEBUDDY_INTERNET_ENV).strip(),
                !"false".equals(all.get(DOC_STYLE_ON)), trimToNull(all.get(DOC_STYLE_TEXT)),
                number(all, CHAT_TURN_MAX_TOOL_CALLS, DEFAULT_CHAT_TURN_MAX_TOOL_CALLS), decimal(all, USER_MONTHLY_QUOTA, userMonthlyDefault()),
                currency(all), cnyRate(all), positive(all.get(QODER_CREDIT_CNY)),
                number(all, CHAT_TURN_MAX_MINUTES, DEFAULT_CHAT_TURN_MAX_MINUTES),
                trimToNull(all.get(COMPANY_TIMEZONE)), securityRetentionDays(all),
                spendAnomalyFactor(all), spendAnomalyMinUsd(all), childConcurrencyLimit(all),
                stepBudgetUsd(all), number(all, STEP_BUDGET_MINUTES, 0), number(all, STEP_BUDGET_TOOL_CALLS, 0));
    }

    /** The company's time zone for reports, or null when not set (then the viewer's browser time zone is used). */
    public ZoneId companyZone() {
        return zone(store.all().get(COMPANY_TIMEZONE));
    }

    /** The zone days are cut in for reports: the company's when set, else the browser's, else the server's. */
    public ZoneId reportingZone(String browserTz) {
        ZoneId set = companyZone();
        if (set != null) {
            return set;
        }
        ZoneId browser = zone(browserTz);
        return browser == null ? ZoneId.systemDefault() : browser;
    }

    private static ZoneId zone(String id) {
        String v = trimToNull(id);
        if (v == null) {
            return null;
        }
        try {
            return ZoneId.of(v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** How many days security records are kept (30–730; default 180). */
    public int securityRetentionDays() {
        return securityRetentionDays(store.all());
    }

    private static int securityRetentionDays(java.util.Map<String, String> all) {
        try {
            String saved = trimToNull(all.get(SECURITY_RETENTION_DAYS));
            int days = saved == null ? DEFAULT_SECURITY_RETENTION_DAYS : Integer.parseInt(saved);
            return days >= 30 && days <= 730 ? days : DEFAULT_SECURITY_RETENTION_DAYS;
        } catch (NumberFormatException e) {
            return DEFAULT_SECURITY_RETENTION_DAYS;
        }
    }

    /** Spend is anomalous at this multiple of the 30-day daily average (default 3). */
    public double spendAnomalyFactor() {
        return spendAnomalyFactor(store.all());
    }

    private static double spendAnomalyFactor(java.util.Map<String, String> all) {
        double v = decimal(all, SPEND_ANOMALY_FACTOR, DEFAULT_SPEND_ANOMALY_FACTOR);
        return v >= 1 && v <= 100 ? v : DEFAULT_SPEND_ANOMALY_FACTOR;
    }

    /** Spend is only flagged anomalous once it reaches this many USD in a day (default 20). */
    public double spendAnomalyMinUsd() {
        return spendAnomalyMinUsd(store.all());
    }

    private static double spendAnomalyMinUsd(java.util.Map<String, String> all) {
        double v = decimal(all, SPEND_ANOMALY_MIN_USD, DEFAULT_SPEND_ANOMALY_MIN_USD);
        return v >= 0 && v <= 100_000 ? v : DEFAULT_SPEND_ANOMALY_MIN_USD;
    }

    /** One task step stops once it has spent this many USD (0 = no limit). */
    public double stepBudgetUsd() {
        return stepBudgetUsd(store.all());
    }

    private static double stepBudgetUsd(java.util.Map<String, String> all) {
        double v = decimal(all, STEP_BUDGET_USD, 0);
        return v >= 0 && v <= MAX_STEP_BUDGET_USD ? v : 0;
    }

    /** One task step stops after this many minutes (0 = no limit). */
    public int stepBudgetMinutes() {
        return number(store.all(), STEP_BUDGET_MINUTES, 0);
    }

    /** One task step stops after this many tool calls (0 = no limit). */
    public int stepBudgetToolCalls() {
        return number(store.all(), STEP_BUDGET_TOOL_CALLS, 0);
    }

    /** The currency usage amounts are shown in: USD (the default) or CNY. */
    public String displayCurrency() {
        return currency(store.all());
    }

    /** CNY per USD, for showing amounts in CNY. */
    public java.math.BigDecimal cnyExchangeRate() {
        return cnyRate(store.all());
    }

    /** CNY one Qoder credit costs the company; empty until an admin sets it. */
    public java.util.Optional<java.math.BigDecimal> qoderCreditPriceCny() {
        return java.util.Optional.ofNullable(positive(store.all().get(QODER_CREDIT_CNY)));
    }

    private static java.math.BigDecimal positive(String saved) {
        try {
            java.math.BigDecimal v = trimToNull(saved) == null ? null : new java.math.BigDecimal(saved.strip());
            return v == null || v.signum() <= 0 ? null : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String requireCreditPrice(java.math.BigDecimal value) {
        if (value.signum() < 0 || value.compareTo(new java.math.BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("Qoder 积分单价要在 0 到 1000 元之间（0 表示不设）");
        }
        return value.signum() == 0 ? null : value.setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private String currency(Map<String, String> all) {
        String saved = trimToNull(all.get(DISPLAY_CURRENCY));
        if (saved != null) {
            return CNY.equals(saved) ? CNY : USD;
        }
        return CNY.equalsIgnoreCase(defaultDisplayCurrency == null ? "" : defaultDisplayCurrency.strip()) ? CNY : USD;
    }

    private java.math.BigDecimal cnyRate(Map<String, String> all) {
        try {
            String v = trimToNull(all.get(CNY_RATE));
            java.math.BigDecimal rate = v == null ? null : new java.math.BigDecimal(v);
            if (rate != null && rate.signum() > 0) {
                return rate;
            }
        } catch (NumberFormatException ignored) {
            // unreadable saved value: use the deploy default
        }
        java.math.BigDecimal fallback = defaultCnyRate;
        return fallback == null || fallback.signum() <= 0 || fallback.compareTo(new java.math.BigDecimal("1000")) > 0
                ? DEFAULT_CNY_RATE : fallback;
    }

    /** The deploy default for each person's monthly quota, kept inside the range an admin may save. */
    private double userMonthlyDefault() {
        double v = defaultUserMonthlyQuota;
        return Double.isFinite(v) && v >= 0 && v <= 1_000_000 ? v : DEFAULT_USER_MONTHLY_QUOTA;
    }

    private static String requireCurrency(String value) {
        String v = value.strip().toUpperCase(java.util.Locale.ROOT);
        if (!USD.equals(v) && !CNY.equals(v)) {
            throw new IllegalArgumentException("展示货币只能是 USD 或 CNY，收到：" + value);
        }
        return v;
    }

    private static java.math.BigDecimal requireRate(java.math.BigDecimal value) {
        // Rounded first: an extreme scale (1E-1000000) would otherwise be stored as a huge string.
        java.math.BigDecimal rate = value.compareTo(new java.math.BigDecimal("1000")) > 0 ? value
                : value.setScale(6, java.math.RoundingMode.HALF_UP);
        if (rate.signum() <= 0 || rate.compareTo(new java.math.BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("人民币汇率要大于 0、不超过 1000");
        }
        return rate.stripTrailingZeros();
    }

    /** One of CodeBuddy's regions, lower-cased; anything else is refused. */
    private static String requireCodebuddyInternetEnvironment(String value) {
        String v = value.strip().toLowerCase(java.util.Locale.ROOT);
        if (!CODEBUDDY_INTERNET_ENVS.contains(v)) {
            throw new IllegalArgumentException("CodeBuddy 区域只能是 " + String.join(" / ",
                    new java.util.TreeSet<>(CODEBUDDY_INTERNET_ENVS)) + "，收到：" + value);
        }
        return v;
    }

    /**
     * Only a model the background probe saw answer, under any managed CLI, may become the default:
     * being listed isn't enough. Chat picks the CLI from the model at run time.
     */
    public SystemSettingsDto update(String actor, SystemSettingsDto request) {
        java.util.Map<String, String> before = store.all();
        // Like every other field: null (left out) keeps the saved value, blank clears it.
        String model = request.agentDefaultModel() == null ? agentDefaultModel() : trimToNull(request.agentDefaultModel());
        // Only a newly chosen model is checked: one that has since failed mustn't block saving the other settings.
        if (model != null && !model.equals(agentDefaultModel()) && providerService.cliFor(model).isEmpty()) {
            throw new IllegalArgumentException("Model " + model + " has not passed the inference check");
        }
        // Checked before anything is written, so a refused save changes nothing.
        java.util.List<String> fixed = request.taskFixedModels() == null ? savedTaskFixedModels()
                : models(request.taskFixedModels(), savedTaskFixedModels());
        boolean fixedOn = request.taskFixedModelsOn() != null ? request.taskFixedModelsOn()
                : "true".equals(store.all().get(TASK_FIXED_ON));
        if (fixedOn && fixed.isEmpty()) {
            throw new IllegalArgumentException("开启任务固定模型时，至少要选一个模型");
        }
        java.util.List<String> backups = request.backupModels() == null ? null : models(request.backupModels(), backupModels());
        String url = request.publicUrl() == null ? null : publicUrl(request.publicUrl());
        Integer toolCalls = request.chatTurnMaxToolCalls() == null ? null
                : request.chatTurnMaxToolCalls() == 0 ? 0 : bounded(request.chatTurnMaxToolCalls(), 10, 2000, "单轮对话的工具调用上限");
        Integer turnMinutes = request.chatTurnMaxMinutes() == null ? null
                : request.chatTurnMaxMinutes() == 0 ? 0 : bounded(request.chatTurnMaxMinutes(), 3, 240, "单轮对话的时长上限（分钟）");
        String companyName = name(request.companyName(), 100);
        String shortName = name(request.companyShortName(), 20);
        String currency = request.displayCurrency() == null ? null : requireCurrency(request.displayCurrency());
        java.math.BigDecimal rate = request.cnyExchangeRate() == null ? null : requireRate(request.cnyExchangeRate());
        String creditPrice = request.qoderCreditPriceCny() == null ? null : requireCreditPrice(request.qoderCreditPriceCny());
        String timezone = null;
        if (request.companyTimezone() != null) {
            String v = trimToNull(request.companyTimezone());
            if (v != null) {
                try {
                    ZoneId.of(v);
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("公司时区不是有效的时区标识：" + request.companyTimezone());
                }
            }
            timezone = v;
        }
        Integer retentionDays = request.securityRetentionDays();
        if (retentionDays != null && (retentionDays < 30 || retentionDays > 730)) {
            throw new IllegalArgumentException("安全记录保留天数要在 30 到 730 天之间");
        }
        Double anomalyFactor = request.spendAnomalyFactor();
        if (anomalyFactor != null && (anomalyFactor < 1 || anomalyFactor > 100)) {
            throw new IllegalArgumentException("花费异常倍数要在 1 到 100 之间");
        }
        Double anomalyMin = request.spendAnomalyMinUsd();
        if (anomalyMin != null && (anomalyMin < 0 || anomalyMin > 100_000)) {
            throw new IllegalArgumentException("花费异常的最低金额要在 0 到 100000 美元之间");
        }
        Integer childLimit = request.requirementChildConcurrencyLimit() == null ? null
                : bounded(request.requirementChildConcurrencyLimit(), MIN_REQUIREMENT_CHILD_CONCURRENCY_LIMIT,
                        MAX_REQUIREMENT_CHILD_CONCURRENCY_LIMIT, "同父子需求并发上限");
        Double stepUsd = request.stepBudgetUsd();
        if (stepUsd != null && (stepUsd < 0 || stepUsd > MAX_STEP_BUDGET_USD)) {
            throw new IllegalArgumentException("单步费用上限要在 0 到 10000 美元之间（0 表示不限）");
        }
        Integer stepMinutes = request.stepBudgetMinutes();
        if (stepMinutes != null && (stepMinutes < 0 || stepMinutes > MAX_STEP_BUDGET_MINUTES)) {
            throw new IllegalArgumentException("单步时长上限要在 0 到 1440 分钟之间（0 表示不限）");
        }
        Integer stepToolCalls = request.stepBudgetToolCalls();
        if (stepToolCalls != null && (stepToolCalls < 0 || stepToolCalls > MAX_STEP_BUDGET_TOOL_CALLS)) {
            throw new IllegalArgumentException("单步工具调用上限要在 0 到 100000 次之间（0 表示不限）");
        }

        store.put(AGENT_DEFAULT_MODEL, model);
        if (request.companyName() != null) {
            store.put(COMPANY_NAME, companyName);
        }
        if (request.companyShortName() != null) {
            store.put(COMPANY_SHORT_NAME, shortName);
        }
        if (backups != null) {
            store.put(BACKUP_MODELS, join(backups));
        }
        store.put(TASK_FIXED_MODELS, join(fixed));
        store.put(TASK_FIXED_ON, fixedOn ? "true" : null);
        if (request.publicUrl() != null) {
            store.put(PUBLIC_URL, url);
        }
        if (request.userMonthlyQuotaUsd() != null) {
            double usd = request.userMonthlyQuotaUsd();
            if (usd < 0 || usd > 1_000_000) {
                throw new IllegalArgumentException("每人每月默认额度要在 0 到 1000000 美元之间（0 表示不限）");
            }
            store.put(USER_MONTHLY_QUOTA, String.valueOf(usd)); // "0" kept: no limit, not "back to the default"
        }
        if (toolCalls != null) {
            store.put(CHAT_TURN_MAX_TOOL_CALLS, String.valueOf(toolCalls));
        }
        if (turnMinutes != null) {
            store.put(CHAT_TURN_MAX_MINUTES, String.valueOf(turnMinutes));
        }
        if (childLimit != null) {
            store.put(REQUIREMENT_CHILD_CONCURRENCY_LIMIT, String.valueOf(childLimit));
        }
        if (request.docStyleOn() != null) {
            store.put(DOC_STYLE_ON, String.valueOf(request.docStyleOn()));
        }
        if (request.docStyleText() != null) {
            store.put(DOC_STYLE_TEXT, request.docStyleText().strip());
        }
        if (currency != null) {
            store.put(DISPLAY_CURRENCY, currency);
        }
        if (rate != null) {
            store.put(CNY_RATE, rate.toPlainString());
        }
        if (request.qoderCreditPriceCny() != null) {
            store.put(QODER_CREDIT_CNY, creditPrice); // 0 clears it
        }
        if (request.codebuddyInternetEnvironment() != null) {
            store.put(CODEBUDDY_INTERNET_ENV, requireCodebuddyInternetEnvironment(request.codebuddyInternetEnvironment()));
        }
        if (request.companyTimezone() != null) {
            store.put(COMPANY_TIMEZONE, timezone);
        }
        if (retentionDays != null) {
            store.put(SECURITY_RETENTION_DAYS, String.valueOf(retentionDays));
        }
        if (anomalyFactor != null) {
            store.put(SPEND_ANOMALY_FACTOR, String.valueOf(anomalyFactor));
        }
        if (anomalyMin != null) {
            store.put(SPEND_ANOMALY_MIN_USD, String.valueOf(anomalyMin));
        }
        if (stepUsd != null) {
            store.put(STEP_BUDGET_USD, String.valueOf(stepUsd));
        }
        if (stepMinutes != null) {
            store.put(STEP_BUDGET_MINUTES, String.valueOf(stepMinutes));
        }
        if (stepToolCalls != null) {
            store.put(STEP_BUDGET_TOOL_CALLS, String.valueOf(stepToolCalls));
        }
        diff(actor, "company", before, AGENT_DEFAULT_MODEL, COMPANY_NAME, COMPANY_SHORT_NAME, BACKUP_MODELS,
                TASK_FIXED_MODELS, TASK_FIXED_ON, PUBLIC_URL, USER_MONTHLY_QUOTA, CHAT_TURN_MAX_TOOL_CALLS,
                CHAT_TURN_MAX_MINUTES, REQUIREMENT_CHILD_CONCURRENCY_LIMIT, DOC_STYLE_ON, DOC_STYLE_TEXT,
                DISPLAY_CURRENCY, CNY_RATE, QODER_CREDIT_CNY, CODEBUDDY_INTERNET_ENV, COMPANY_TIMEZONE);
        diff(actor, "security", before, SECURITY_RETENTION_DAYS, SPEND_ANOMALY_FACTOR, SPEND_ANOMALY_MIN_USD,
                STEP_BUDGET_USD, STEP_BUDGET_MINUTES, STEP_BUDGET_TOOL_CALLS);
        return get();
    }

    /** What changed, old against new; the log is skipped when there's none (tests) or nothing moved. */
    private void diff(String actor, String area, java.util.Map<String, String> before, String... keys) {
        if (audit == null) {
            return;
        }
        java.util.Map<String, String> after = store.all();
        for (String key : keys) {
            String old = before.get(key) == null ? "" : before.get(key).strip();
            String now = after.get(key) == null ? "" : after.get(key).strip();
            if (!old.equals(now)) {
                audit.recordChange(actor, area, key, old, now);
            }
        }
    }

    /**
     * Trimmed, without repeats; like the default model, only one the probe saw answer, unless it was already saved
     * (one that has since failed mustn't block saving the rest).
     */
    private java.util.List<String> models(java.util.List<String> requested, java.util.List<String> saved) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String m : requested) {
            String id = trimToNull(m);
            if (id == null || out.contains(id)) {
                continue;
            }
            if (!saved.contains(id) && providerService.cliFor(id).isEmpty()) {
                throw new IllegalArgumentException("Model " + id + " has not passed the inference check");
            }
            out.add(id);
        }
        return out;
    }

    private static String join(java.util.List<String> ids) {
        return ids.isEmpty() ? null : String.join(",", ids);
    }

    /** One chat reply stops after this many tool calls (0 = no limit). */
    /** Each person's monthly limit in USD unless set apart for them; 0 = no limit. */
    public double userMonthlyQuotaUsd() {
        return decimal(store.all(), USER_MONTHLY_QUOTA, userMonthlyDefault());
    }

    /** The inbox's quiet window and daily digest time, as the administrator set them (defaults when unset). */
    public com.superagent.api.settings.InboxSettingsDto inboxSettings() {
        Map<String, String> all = store.all();
        return new com.superagent.api.settings.InboxSettingsDto(
                com.superagent.core.inbox.InboxSettings.quietMinutes(all),
                com.superagent.core.inbox.InboxSettings.digestTime(all).toString(),
                com.superagent.core.inbox.InboxSettings.digestPush(all),
                com.superagent.core.inbox.InboxSettings.upgradeNotify(all),
                com.superagent.core.inbox.InboxSettings.upgradeTodo(all),
                csvList(all, com.superagent.core.inbox.InboxSettings.BLOCKED_KEYWORDS),
                csvList(all, com.superagent.core.inbox.InboxSettings.BLOCKED_SOURCES),
                com.superagent.core.inbox.InboxSettings.autoTaskMode(all) != null,
                "create".equals(com.superagent.core.inbox.InboxSettings.autoTaskMode(all)),
                com.superagent.core.inbox.InboxSettings.autoTaskKeywords(all),
                com.superagent.core.inbox.InboxSettings.autoTaskMax(all),
                com.superagent.core.inbox.InboxSettings.clusterRetentionDays(all,
                        Math.max(0, defaultClusterRetentionDays)),
                com.superagent.core.inbox.InboxSettings.notificationRetentionDays(all,
                        Math.max(0, defaultNotificationRetentionDays)),
                csvList(all, com.superagent.core.inbox.InboxSettings.IMPORTANT_PEOPLE),
                csvList(all, com.superagent.core.inbox.InboxSettings.URGENT_WORDS),
                trimToNull(all.get(com.superagent.core.inbox.InboxSettings.DND_START)),
                trimToNull(all.get(com.superagent.core.inbox.InboxSettings.DND_END)),
                com.superagent.core.inbox.InboxSettings.actionThreshold(all),
                com.superagent.core.inbox.InboxSettings.notifyPerHour(all),
                com.superagent.core.inbox.InboxSettings.modelDecide(all),
                com.superagent.core.inbox.InboxSettings.modelDecideMax(all),
                com.superagent.core.inbox.InboxSettings.modelDecideModel(all),
                com.superagent.core.inbox.InboxSettings.semanticMerge(all),
                com.superagent.core.inbox.InboxSettings.mergeWindowDays(all),
                com.superagent.core.inbox.InboxSettings.autoTaskProjectMax(all),
                com.superagent.core.inbox.InboxSettings.retentionDays(all, Math.max(1, defaultRetentionDays)));
    }

    /**
     * Saves the inbox settings: null keeps a value, a blank digest time restores the default. The quiet window is
     * how long a conversation has to stay still before its messages are handled, so it must be a real minute count.
     */
    public com.superagent.api.settings.InboxSettingsDto updateInbox(String actor, com.superagent.api.settings.InboxSettingsDto request) {
        java.util.Map<String, String> before = store.all();
        if (request.quietMinutes() != null) {
            int minutes = request.quietMinutes();
            if (minutes < 1 || minutes > 240) {
                throw new IllegalArgumentException("静默时长要在 1 到 240 分钟之间");
            }
            store.put(com.superagent.core.inbox.InboxSettings.QUIET_MINUTES, String.valueOf(minutes));
        }
        if (request.digestTime() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.DIGEST_TIME,
                    com.superagent.core.inbox.InboxSettings.checkDigestTime(request.digestTime()));
        }
        if (request.digestPush() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.DIGEST_PUSH, String.valueOf(request.digestPush()));
        }
        if (request.upgradeNotify() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.UPGRADE_NOTIFY, String.valueOf(request.upgradeNotify()));
        }
        if (request.upgradeTodo() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.UPGRADE_TODO, String.valueOf(request.upgradeTodo()));
        }
        if (request.blockedKeywords() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.BLOCKED_KEYWORDS, joined(request.blockedKeywords()));
        }
        if (request.blockedSources() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.BLOCKED_SOURCES, joined(request.blockedSources()));
        }
        if (request.autoTask() != null || request.autoTaskCreate() != null) {
            boolean create = Boolean.TRUE.equals(request.autoTaskCreate());
            boolean propose = request.autoTask() != null ? request.autoTask() : !create;
            store.put(com.superagent.core.inbox.InboxSettings.AUTO_TASK,
                    create ? "create" : propose ? "propose" : "off");
        }
        if (request.autoTaskKeywords() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.AUTO_TASK_KEYWORDS, joined(request.autoTaskKeywords()));
        }
        if (request.autoTaskMax() != null) {
            int max = request.autoTaskMax();
            if (max < 1 || max > 50) {
                throw new IllegalArgumentException("每天最多提议数量要在 1 到 50 之间");
            }
            store.put(com.superagent.core.inbox.InboxSettings.AUTO_TASK_MAX, String.valueOf(max));
        }
        if (request.clusterRetentionDays() != null) {
            int days = request.clusterRetentionDays();
            if (days < 0 || days > 3650) {
                throw new IllegalArgumentException("事件保留天数要在 0 到 3650 之间（0 表示永久保留）");
            }
            store.put(com.superagent.core.inbox.InboxSettings.CLUSTER_RETENTION_DAYS, String.valueOf(days));
        }
        if (request.notificationRetentionDays() != null) {
            int days = request.notificationRetentionDays();
            if (days < 0 || days > 3650) {
                throw new IllegalArgumentException("通知保留天数要在 0 到 3650 之间（0 表示永久保留）");
            }
            store.put(com.superagent.core.inbox.InboxSettings.NOTIFICATION_RETENTION_DAYS, String.valueOf(days));
        }
        if (request.importantPeople() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.IMPORTANT_PEOPLE, joined(request.importantPeople()));
        }
        if (request.urgentWords() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.URGENT_WORDS, joined(request.urgentWords()));
        }
        if (request.dndStart() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.DND_START,
                    com.superagent.core.inbox.InboxSettings.checkDigestTime(request.dndStart()));
        }
        if (request.dndEnd() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.DND_END,
                    com.superagent.core.inbox.InboxSettings.checkDigestTime(request.dndEnd()));
        }
        if (request.actionThreshold() != null) {
            double v = request.actionThreshold();
            if (v < 0 || v > 1) {
                throw new IllegalArgumentException("动作门槛要在 0 到 1 之间（0 表示不设门槛）");
            }
            store.put(com.superagent.core.inbox.InboxSettings.ACTION_THRESHOLD, String.valueOf(v));
        }
        if (request.notifyPerHour() != null) {
            int cap = request.notifyPerHour();
            if (cap < 0 || cap > 500) {
                throw new IllegalArgumentException("每小时通知上限要在 0 到 500 之间（0 表示不限）");
            }
            store.put(com.superagent.core.inbox.InboxSettings.NOTIFY_PER_HOUR, String.valueOf(cap));
        }
        if (request.modelDecide() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.MODEL_DECIDE, String.valueOf(request.modelDecide()));
        }
        if (request.modelDecideMax() != null) {
            int max = request.modelDecideMax();
            if (max < 0 || max > 10_000) {
                throw new IllegalArgumentException("每天最多模型判断次数要在 0 到 10000 之间（0 表示不限）");
            }
            store.put(com.superagent.core.inbox.InboxSettings.MODEL_DECIDE_MAX, String.valueOf(max));
        }
        if (request.modelDecideModel() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.MODEL_DECIDE_MODEL, request.modelDecideModel().strip());
        }
        if (request.semanticMerge() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.SEMANTIC_MERGE, String.valueOf(request.semanticMerge()));
        }
        if (request.mergeWindowDays() != null) {
            int days = request.mergeWindowDays();
            if (days < 1 || days > 90) {
                throw new IllegalArgumentException("跨会话合并的回看天数要在 1 到 90 之间");
            }
            store.put(com.superagent.core.inbox.InboxSettings.MERGE_WINDOW_DAYS, String.valueOf(days));
        }
        if (request.autoTaskProjectMax() != null) {
            int max = request.autoTaskProjectMax();
            if (max < 1 || max > 50) {
                throw new IllegalArgumentException("每个项目每天最多提议数量要在 1 到 50 之间");
            }
            store.put(com.superagent.core.inbox.InboxSettings.AUTO_TASK_PROJECT_MAX, String.valueOf(max));
        }
        if (request.retentionDays() != null) {
            int days = request.retentionDays();
            if (days < 1 || days > 3650) {
                throw new IllegalArgumentException("消息保留天数要在 1 到 3650 之间");
            }
            store.put(com.superagent.core.inbox.InboxSettings.RETENTION_DAYS, String.valueOf(days));
        }
        diff(actor, "inbox", before, com.superagent.core.inbox.InboxSettings.QUIET_MINUTES,
                com.superagent.core.inbox.InboxSettings.DIGEST_TIME, com.superagent.core.inbox.InboxSettings.UPGRADE_NOTIFY,
                com.superagent.core.inbox.InboxSettings.UPGRADE_TODO,
                com.superagent.core.inbox.InboxSettings.BLOCKED_KEYWORDS,
                com.superagent.core.inbox.InboxSettings.BLOCKED_SOURCES,
                com.superagent.core.inbox.InboxSettings.RETENTION_DAYS);
        return inboxSettings();
    }

    private static java.util.List<String> csvList(Map<String, String> all, String key) {
        String raw = trimToNull(all.get(key));
        if (raw == null || raw.isBlank()) {
            return java.util.List.of();
        }
        return java.util.Arrays.stream(raw.split(",")).map(String::strip)
                .filter(v -> !v.isEmpty()).distinct().toList();
    }

    private static String joined(java.util.List<String> values) {
        if (values == null) {
            return "";
        }
        return values.stream().map(v -> v == null ? "" : v.strip()).filter(v -> !v.isEmpty()).distinct()
                .collect(java.util.stream.Collectors.joining(","));
    }

    public int chatTurnMaxToolCalls() {
        return number(store.all(), CHAT_TURN_MAX_TOOL_CALLS, DEFAULT_CHAT_TURN_MAX_TOOL_CALLS);
    }

    public int chatTurnMaxMinutes() {
        return number(store.all(), CHAT_TURN_MAX_MINUTES, DEFAULT_CHAT_TURN_MAX_MINUTES);
    }

    /** How many children of one parent requirement may be in progress at once (1-5, default 2). */
    public int requirementChildConcurrencyLimit() {
        return childConcurrencyLimit(store.all());
    }

    private static int childConcurrencyLimit(Map<String, String> all) {
        int v = number(all, REQUIREMENT_CHILD_CONCURRENCY_LIMIT, DEFAULT_REQUIREMENT_CHILD_CONCURRENCY_LIMIT);
        return v < MIN_REQUIREMENT_CHILD_CONCURRENCY_LIMIT || v > MAX_REQUIREMENT_CHILD_CONCURRENCY_LIMIT
                ? DEFAULT_REQUIREMENT_CHILD_CONCURRENCY_LIMIT : v;
    }

    private static double decimal(Map<String, String> all, String key, double fallback) {
        try {
            String v = trimToNull(all.get(key));
            return v == null ? fallback : Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int number(Map<String, String> all, String key, int fallback) {
        try {
            String v = trimToNull(all.get(key));
            return v == null ? fallback : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int bounded(int value, int min, int max, String what) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(what + "要在 " + min + " 到 " + max + " 之间");
        }
        return value;
    }

    /** The model conversations run on (and that judges each task's model), or null for the CLI's own default. */
    public String agentDefaultModel() {
        return get().agentDefaultModel();
    }

    /** Where conversations go, in order, when the default model can't run. */
    public java.util.List<String> backupModels() {
        return list(store.all(), BACKUP_MODELS);
    }

    /**
     * The models every task is held to, or empty when tasks get a model picked for them. Never empty while on (saving
     * refuses that), but what's listed may since have stopped running: the router judges that.
     */
    public java.util.List<String> taskFixedModels() {
        Map<String, String> all = store.all();
        return "true".equals(all.get(TASK_FIXED_ON)) ? list(all, TASK_FIXED_MODELS) : java.util.List.of();
    }

    private java.util.List<String> savedTaskFixedModels() {
        return list(store.all(), TASK_FIXED_MODELS);
    }

    private static java.util.List<String> list(Map<String, String> all, String key) {
        String v = trimToNull(all.get(key));
        return v == null ? java.util.List.of() : java.util.Arrays.stream(v.split(",")).map(String::strip)
                .filter(x -> !x.isEmpty()).toList();
    }

    /** How people reach this server from outside, set by the admin; null when it should follow the request. */
    public String publicUrl() {
        return trimToNull(store.all().get(PUBLIC_URL));
    }

    /** Scheme and host required (a path is fine, for a server under a sub-path); no query, no trailing slash. */
    private static String publicUrl(String value) {
        String v = trimToNull(value);
        if (v == null) {
            return null;
        }
        java.net.URI uri;
        try {
            uri = new java.net.URI(v);
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException("公网访问地址格式不对：" + v);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("公网访问地址要以 http:// 或 https:// 开头，例如 https://ai.company.com");
        }
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    private static String name(String value, int max) {
        String v = trimToNull(value);
        if (v != null && v.length() > max) {
            throw new IllegalArgumentException("Company name is longer than " + max + " characters");
        }
        return v;
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

}
