package com.superagent.platform.settings;

import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.provider.ProviderService;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Reads and writes the platform-wide defaults that apply to every user. */
@Service
public class SettingsService {

    static final String CODE_ROOTS = "task.local-roots";
    static final String AGENT_DEFAULT_MODEL = "agent.default-model";
    static final String COMPANY_NAME = "company.name";
    static final String COMPANY_SHORT_NAME = "company.short-name";
    static final String PUBLIC_URL = "app.public-url";
    static final String BACKUP_MODELS = "agent.backup-models";
    static final String TASK_FIXED_ON = "task.fixed-models.on";
    static final String TASK_FIXED_MODELS = "task.fixed-models";
    static final String CHAT_TURN_MAX_TOOL_CALLS = "chat.turn.max-tool-calls";
    static final String USER_MONTHLY_QUOTA = "quota.user.monthly-usd";
    /** Each person's monthly quota (USD) until an admin sets another; 0 = no limit. */
    public static final double DEFAULT_USER_MONTHLY_QUOTA = 500;
    static final String DOC_STYLE_ON = "doc-style.on", DOC_STYLE_SKILL = "doc-style.skill";
    /** The same key the CodeBuddy runner and probe read. */
    static final String CODEBUDDY_INTERNET_ENV = "codebuddy.internet-environment";
    private static final java.util.Set<String> CODEBUDDY_INTERNET_ENVS =
            java.util.Set.of("internal", "public", "ioa", "cloudhosted", "selfhosted");
    public static final int DEFAULT_CHAT_TURN_MAX_TOOL_CALLS = 60;
    static final String DISPLAY_CURRENCY = "usage.display-currency";
    static final String CNY_RATE = "usage.cny-rate";
    public static final String USD = "USD", CNY = "CNY";
    public static final java.math.BigDecimal DEFAULT_CNY_RATE = new java.math.BigDecimal("7.2");

    private final SystemSettingStore store;
    private final ProviderService providerService;

    public SettingsService(SystemSettingStore store, ProviderService providerService) {
        this.store = store;
        this.providerService = providerService;
    }

    private SettingsChangeLogService changeLog; // null in tests: nothing is logged

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setChangeLog(SettingsChangeLogService changeLog) {
        this.changeLog = changeLog;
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

    public SystemSettingsDto get() {
        Map<String, String> all = store.all();
        return new SystemSettingsDto(trimToNull(all.get(AGENT_DEFAULT_MODEL)), companyName(all),
                trimToNull(all.get(COMPANY_SHORT_NAME)), trimToNull(all.get(PUBLIC_URL)), list(all, BACKUP_MODELS),
                "true".equals(all.get(TASK_FIXED_ON)), list(all, TASK_FIXED_MODELS),
                trimToNull(all.get(CODEBUDDY_INTERNET_ENV)) == null ? "internal" : all.get(CODEBUDDY_INTERNET_ENV).strip(),
                !"false".equals(all.get(DOC_STYLE_ON)), trimToNull(all.get(DOC_STYLE_SKILL)),
                number(all, CHAT_TURN_MAX_TOOL_CALLS, DEFAULT_CHAT_TURN_MAX_TOOL_CALLS), decimal(all, USER_MONTHLY_QUOTA, DEFAULT_USER_MONTHLY_QUOTA),
                lines(all, CODE_ROOTS), currency(all), cnyRate(all));
    }

    /** The currency usage amounts are shown in: USD (the default) or CNY. */
    public String displayCurrency() {
        return currency(store.all());
    }

    /** CNY per USD, for showing amounts in CNY. */
    public java.math.BigDecimal cnyExchangeRate() {
        return cnyRate(store.all());
    }

    private static String currency(Map<String, String> all) {
        return CNY.equals(trimToNull(all.get(DISPLAY_CURRENCY))) ? CNY : USD;
    }

    private static java.math.BigDecimal cnyRate(Map<String, String> all) {
        try {
            String v = trimToNull(all.get(CNY_RATE));
            java.math.BigDecimal rate = v == null ? null : new java.math.BigDecimal(v);
            return rate == null || rate.signum() <= 0 ? DEFAULT_CNY_RATE : rate;
        } catch (NumberFormatException e) {
            return DEFAULT_CNY_RATE;
        }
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
        String roots = request.codeRoots() == null ? null : codeRoots(request.codeRoots());
        String companyName = name(request.companyName(), 100);
        String shortName = name(request.companyShortName(), 20);
        String currency = request.displayCurrency() == null ? null : requireCurrency(request.displayCurrency());
        java.math.BigDecimal rate = request.cnyExchangeRate() == null ? null : requireRate(request.cnyExchangeRate());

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
        if (request.codeRoots() != null) {
            store.put(CODE_ROOTS, roots);
        }
        if (toolCalls != null) {
            store.put(CHAT_TURN_MAX_TOOL_CALLS, String.valueOf(toolCalls));
        }
        if (request.docStyleOn() != null) {
            store.put(DOC_STYLE_ON, String.valueOf(request.docStyleOn()));
        }
        if (request.docStyleSkill() != null) {
            store.put(DOC_STYLE_SKILL, request.docStyleSkill().strip());
        }
        if (currency != null) {
            store.put(DISPLAY_CURRENCY, currency);
        }
        if (rate != null) {
            store.put(CNY_RATE, rate.toPlainString());
        }
        if (request.codebuddyInternetEnvironment() != null) {
            store.put(CODEBUDDY_INTERNET_ENV, requireCodebuddyInternetEnvironment(request.codebuddyInternetEnvironment()));
        }
        diff(actor, "company", before, AGENT_DEFAULT_MODEL, COMPANY_NAME, COMPANY_SHORT_NAME, BACKUP_MODELS,
                TASK_FIXED_MODELS, TASK_FIXED_ON, PUBLIC_URL, USER_MONTHLY_QUOTA, CODE_ROOTS, CHAT_TURN_MAX_TOOL_CALLS,
                DOC_STYLE_ON, DOC_STYLE_SKILL, DISPLAY_CURRENCY, CNY_RATE, CODEBUDDY_INTERNET_ENV);
        return get();
    }

    /** What changed, old against new; the log is skipped when there's none (tests) or nothing moved. */
    private void diff(String actor, String area, java.util.Map<String, String> before, String... keys) {
        if (changeLog == null) {
            return;
        }
        java.util.Map<String, String> after = store.all();
        for (String key : keys) {
            String old = before.get(key) == null ? "" : before.get(key).strip();
            String now = after.get(key) == null ? "" : after.get(key).strip();
            if (!old.equals(now)) {
                changeLog.record(actor, area, key, old, now);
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
        return decimal(store.all(), USER_MONTHLY_QUOTA, DEFAULT_USER_MONTHLY_QUOTA);
    }

    /** The inbox's quiet window and daily digest time, as the administrator set them (defaults when unset). */
    public com.superagent.api.settings.InboxSettingsDto inboxSettings() {
        Map<String, String> all = store.all();
        return new com.superagent.api.settings.InboxSettingsDto(
                com.superagent.core.inbox.InboxSettings.quietMinutes(all),
                com.superagent.core.inbox.InboxSettings.digestTime(all).toString(),
                com.superagent.core.inbox.InboxSettings.upgradeNotify(all),
                com.superagent.core.inbox.InboxSettings.upgradeTodo(all));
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
        if (request.upgradeNotify() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.UPGRADE_NOTIFY, String.valueOf(request.upgradeNotify()));
        }
        if (request.upgradeTodo() != null) {
            store.put(com.superagent.core.inbox.InboxSettings.UPGRADE_TODO, String.valueOf(request.upgradeTodo()));
        }
        diff(actor, "inbox", before, com.superagent.core.inbox.InboxSettings.QUIET_MINUTES,
                com.superagent.core.inbox.InboxSettings.DIGEST_TIME, com.superagent.core.inbox.InboxSettings.UPGRADE_NOTIFY,
                com.superagent.core.inbox.InboxSettings.UPGRADE_TODO);
        return inboxSettings();
    }

    public int chatTurnMaxToolCalls() {
        return number(store.all(), CHAT_TURN_MAX_TOOL_CALLS, DEFAULT_CHAT_TURN_MAX_TOOL_CALLS);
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

    /** Directories tasks may use a local repository under; empty = local repositories are off. */
    public java.util.List<String> codeRoots() {
        return lines(store.all(), CODE_ROOTS);
    }

    // One per line: a path may hold a comma.
    private static java.util.List<String> lines(Map<String, String> all, String key) {
        String v = trimToNull(all.get(key));
        return v == null ? java.util.List.of() : v.lines().map(String::strip).filter(x -> !x.isEmpty()).toList();
    }

    /** Each an existing directory, saved as its real path (no links, no ..), so a check against it can't be walked around. */
    private static String codeRoots(java.util.List<String> requested) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String r : requested) {
            String v = trimToNull(r);
            if (v == null) {
                continue;
            }
            java.nio.file.Path p = java.nio.file.Path.of(v);
            if (!p.isAbsolute()) {
                throw new IllegalArgumentException("代码目录要写完整路径：" + v);
            }
            String real;
            try {
                real = p.toRealPath().toString();
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("这台服务器上没有目录 " + v);
            }
            if (!java.nio.file.Files.isDirectory(p) || real.equals(p.getRoot().toString())) {
                throw new IllegalArgumentException("代码目录要是一个具体的目录（不能是根目录）：" + v);
            }
            if (!out.contains(real)) {
                out.add(real);
            }
        }
        return out.isEmpty() ? null : String.join("\n", out);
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
