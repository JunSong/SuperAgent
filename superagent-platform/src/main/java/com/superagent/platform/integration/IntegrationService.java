package com.superagent.platform.integration;

import com.superagent.api.integration.IntegrationDto;
import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.integration.IntegrationChanged;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Company-wide settings for the outside systems SuperAgent links to: the GitHub and Gitee OAuth apps employees
 * authorize through, the company's Feishu app. Administrators manage them under System Settings; nothing about them lives
 * in the configuration file. Each system declares its fields here, so adding one is a new {@link Definition}.
 *
 * <p>Values sit in the system settings as {@code integration.<key>.<field>}; secrets are encrypted with
 * {@link SecretCipher} and never leave this service except to the code that uses them.
 */
@Service
public class IntegrationService {

    private static final Logger log = LoggerFactory.getLogger(IntegrationService.class);

    public static final String GITHUB = "github";
    public static final String FEISHU = "feishu";
    public static final String GITEE = "gitee";
    public static final String DINGTALK = "dingtalk";
    public static final String WECOM = "wecom";
    public static final String OIDC = "oidc";
    public static final String NOTION = "notion";
    /** WeChat official accounts (公众号), a webhook-only channel. */
    public static final String WECHAT_MP = "wechat_mp";
    /** QQ's official bot platform, webhook events. */
    public static final String QQ_BOT = "qq_bot";
    public static final String SLACK = "slack";
    /** Personal WeChat / QQ through a third-party gateway; off by default, the agreement is the operator's. */
    public static final String WECHAT_PERSONAL = "wechat_personal";
    public static final String QQ_PERSONAL = "qq_personal";
    /** The OAuth app employees authorize Jira Cloud connectors through. */
    public static final String ATLASSIAN = "atlassian";
    /** The company's Confluence site: no app to make, only where it is (self-hosted or Cloud). */
    public static final String CONFLUENCE = "confluence";

    /**
     * {@code options}: the values it can take (a choice, shown as a select), else free text; {@code defaultValue}
     * stands in while it's unset. A field is required unless the definition says otherwise: one only some transports
     * need (Feishu's webhook Verification Token) is optional, so a long-connection-only setup can still be enabled.
     */
    public record FieldDef(String key, String label, boolean secret, List<IntegrationDto.Option> options,
                           String defaultValue, boolean required) {

        public FieldDef(String key, String label, boolean secret) {
            this(key, label, secret, List.of(), null, true);
        }

        public FieldDef(String key, String label, boolean secret, List<IntegrationDto.Option> options, String defaultValue) {
            this(key, label, secret, options, defaultValue, defaultValue == null);
        }
    }

    /** Feishu and Lark are one platform under two domains; the app is made on one of them. */
    public static final String FEISHU_DOMAIN_FEISHU = "feishu";
    public static final String FEISHU_DOMAIN_LARK = "lark";

    /** An office suite: company settings with their own page under Office suites (the organisation follows some). */
    public static final String SUITE = "suite";
    /** Everything else: the Integrations page. */
    public static final String APP = "app";

    /** {@code kind}: {@link #SUITE} or {@link #APP}; {@code callbackPath}: where the provider redirects back to, or null. */
    public record Definition(String key, String name, String kind, String callbackPath, List<FieldDef> fields) {
    }

    private static final List<Definition> DEFINITIONS = List.of(
            new Definition(GITHUB, "GitHub", APP, "/api/v1/oauth/github/callback", List.of(
                    new FieldDef("clientId", "Client ID", false),
                    new FieldDef("clientSecret", "Client Secret", true))),
            new Definition(GITEE, "Gitee（码云）", APP, "/api/v1/oauth/gitee/callback", List.of(
                    new FieldDef("clientId", "Client ID", false),
                    new FieldDef("clientSecret", "Client Secret", true))),
            new Definition(FEISHU, "飞书 / Lark", SUITE, "/api/v1/oauth/feishu-docs/callback", List.of(
                    new FieldDef("domain", "版本", false, List.of(
                            new IntegrationDto.Option(FEISHU_DOMAIN_FEISHU, "飞书（中国版，open.feishu.cn）"),
                            new IntegrationDto.Option(FEISHU_DOMAIN_LARK, "Lark（国际版，open.larksuite.com）")), FEISHU_DOMAIN_FEISHU),
                    new FieldDef("appId", "App ID", false),
                    new FieldDef("appSecret", "App Secret", true),
                    new FieldDef("verificationToken", "事件订阅 Verification Token", true, List.of(), null, false),
                    new FieldDef("encryptKey", "事件订阅 Encrypt Key（加密推送时）", true, List.of(), null, false))),
            new Definition(DINGTALK, "钉钉", SUITE, "/api/v1/channels/dingtalk/callback", List.of(
                    new FieldDef("clientId", "Client ID（AppKey）", false),
                    new FieldDef("clientSecret", "Client Secret（AppSecret）", true),
                    new FieldDef("callbackToken", "回调 Token", true, List.of(), null, false),
                    new FieldDef("callbackAesKey", "回调 AesKey（加密推送时）", true, List.of(), null, false))),
            // The callback URL is shown per company (the path ends in the company's id): see toDto.
            new Definition(WECOM, "企业微信", SUITE, "/api/v1/wecom/callback", List.of(
                    new FieldDef("corpId", "企业 ID（CorpId）", false),
                    new FieldDef("agentId", "应用 AgentId", false),
                    new FieldDef("secret", "应用 Secret", true),
                    new FieldDef("callbackToken", "回调 Token", true),
                    new FieldDef("encodingAesKey", "回调 EncodingAESKey", true))),
            // Sign-in through an OpenID Connect provider; the redirect URI ends in /api/v1/auth/sso/oidc/callback.
            new Definition(OIDC, "SSO（OIDC）", APP, "/api/v1/auth/sso/oidc/callback", List.of(
                    new FieldDef("label", "登录页显示名", false, List.of(), "", false),
                    new FieldDef("issuer", "Issuer（如 https://accounts.google.com）", false),
                    new FieldDef("clientId", "Client ID", false),
                    new FieldDef("clientSecret", "Client Secret", true),
                    new FieldDef("scopes", "Scope", false, List.of(), "openid email profile", false))),
            new Definition(NOTION, "Notion", APP, "/api/v1/oauth/notion/callback", List.of(
                    new FieldDef("clientId", "OAuth Client ID", false),
                    new FieldDef("clientSecret", "OAuth Client Secret", true))),
            new Definition(WECHAT_MP, "微信公众号", APP, null, List.of(
                    new FieldDef("appId", "AppID", false),
                    new FieldDef("appSecret", "AppSecret", true),
                    new FieldDef("token", "服务器 Token", true),
                    new FieldDef("encodingAesKey", "EncodingAESKey（安全模式）", true, List.of(), null, false))),
            new Definition(QQ_BOT, "QQ 机器人", APP, null, List.of(
                    new FieldDef("appId", "AppID", false),
                    new FieldDef("secret", "Secret", true),
                    new FieldDef("token", "Webhook Token", true))),
            new Definition(SLACK, "Slack", SUITE, null, List.of(
                    new FieldDef("botToken", "Bot Token", true),
                    new FieldDef("verificationToken", "Verification Token", true, List.of(), null, false),
                    new FieldDef("signingSecret", "Signing Secret", true, List.of(), null, false))),
            new Definition(WECHAT_PERSONAL, "微信（个人）", APP, null, List.of(
                    new FieldDef("gatewayUrl", "网关地址", false),
                    new FieldDef("gatewayToken", "网关 Token", true))),
            new Definition(QQ_PERSONAL, "QQ（个人）", APP, null, List.of(
                    new FieldDef("gatewayUrl", "网关地址", false),
                    new FieldDef("gatewayToken", "网关 Token", true))),
            new Definition(ATLASSIAN, "Atlassian（Jira Cloud）", APP, "/api/v1/oauth/atlassian/callback", List.of(
                    new FieldDef("clientId", "Client ID", false),
                    new FieldDef("clientSecret", "Client Secret", true))),
            new Definition(CONFLUENCE, "Confluence", APP, null, List.of(
                    new FieldDef("url", "站点地址", false))));

    /** The office suites: what the office-software page lists. */
    public static List<String> suiteKeys() {
        return DEFINITIONS.stream().filter(d -> SUITE.equals(d.kind())).map(Definition::key).toList();
    }

    /** The suites whose address book the organisation can follow (each has a directory client). */
    public static List<String> directorySuiteKeys() {
        return List.of(FEISHU, DINGTALK, WECOM);
    }

    /**
     * Live connection state reported by whatever runs an integration (Feishu's long connection), per company; not
     * stored.
     */
    private record Status(String state, String error) {
    }

    private final SystemSettingStore store;
    private final SecretCipher cipher;
    private final ApplicationEventPublisher publisher;
    private final ChannelModeService modes;
    private final Map<String, Status> statuses = new ConcurrentHashMap<>();

    public IntegrationService(SystemSettingStore store, SecretCipher cipher, ApplicationEventPublisher publisher,
                              ChannelModeService modes) {
        this.store = store;
        this.cipher = cipher;
        this.publisher = publisher;
        this.modes = modes;
    }

    /** Every integration, for administrators; {@code baseUrl} is how this server is reached, for callback URLs. */
    public List<IntegrationDto> list(String baseUrl) {
        Map<String, String> all = store.all();
        return DEFINITIONS.stream().map(d -> toDto(d, all, baseUrl)).toList();
    }

    public IntegrationDto update(String key, SaveIntegrationRequest request, String baseUrl) {
        Definition d = definition(key);
        Map<String, String> values = request.values() == null ? Map.of() : request.values();
        Map<String, String> all = store.all();
        Map<String, String> next = new LinkedHashMap<>();
        for (FieldDef f : d.fields()) {
            String raw = blank(values.get(f.key()));
            String given = raw != null && CONFLUENCE.equals(key) && "url".equals(f.key()) ? siteUrl(raw) : raw;
            if (f.secret()) {
                // A blank secret keeps the stored one: the browser never has it to send back.
                next.put(f.key(), given != null ? cipher.encrypt(given) : blank(all.get(name(key, f.key()))));
            } else if (!f.options().isEmpty() && given != null
                    && f.options().stream().noneMatch(o -> o.value().equals(given))) {
                throw new IllegalArgumentException(f.label() + " must be one of "
                        + f.options().stream().map(IntegrationDto.Option::value).toList());
            } else {
                next.put(f.key(), given);
            }
        }
        boolean enabled = request.enabled() != null ? request.enabled() : "true".equals(all.get(name(key, "enabled")));
        if (enabled) {
            for (FieldDef f : d.fields()) {
                if (f.required() && next.get(f.key()) == null) {
                    throw new IllegalArgumentException(f.label() + " is required to enable " + d.name());
                }
            }
        }
        next.forEach((field, value) -> store.put(name(key, field), value));
        store.put(name(key, "enabled"), enabled ? "true" : "false");
        if (!enabled) {
            statuses.remove(statusKey(key));
        }
        log.info("integration {} saved ({})", key, enabled ? "enabled" : "disabled");
        publisher.publishEvent(new IntegrationChanged(key));
        return toDto(d, store.all(), baseUrl);
    }

    /** Turns on an integration whose fields are all already filled in; refuses otherwise. */
    public void enable(String key) {
        Definition d = definition(key);
        Map<String, String> all = store.all();
        for (FieldDef f : d.fields()) {
            if (f.required() && blank(all.get(name(key, f.key()))) == null) {
                throw new IllegalArgumentException(f.label() + " is required to enable " + d.name()
                        + "; fill it in under " + (SUITE.equals(d.kind()) ? "Office suites" : "Connections") + " first");
            }
        }
        store.put(name(key, "enabled"), "true");
        publisher.publishEvent(new IntegrationChanged(key));
    }

    /**
     * The values a test would use: what the request gives, else what is stored (secrets decrypted), else the
     * field's default. Never saves anything.
     */
    public Map<String, String> effectiveValues(String key, Map<String, String> values) {
        Definition d = definition(key);
        Map<String, String> all = store.all();
        Map<String, String> out = new LinkedHashMap<>();
        for (FieldDef f : d.fields()) {
            String given = blank(values == null ? null : values.get(f.key()));
            if (given != null) {
                out.put(f.key(), given);
                continue;
            }
            String raw = blank(all.get(name(key, f.key())));
            if (raw == null) {
                if (f.defaultValue() != null) {
                    out.put(f.key(), f.defaultValue());
                }
            } else if (f.secret()) {
                try {
                    out.put(f.key(), cipher.decrypt(raw));
                } catch (IllegalStateException e) {
                    log.warn("integration {}: stored {} can't be decrypted", key, f.key());
                }
            } else {
                out.put(f.key(), raw);
            }
        }
        return out;
    }

    // --- for the code that uses an integration ---

    /** Enabled, with every field filled in. */
    public boolean ready(String key) {
        Map<String, String> all = store.all();
        Definition d = definition(key);
        return "true".equals(all.get(name(key, "enabled")))
                && d.fields().stream().allMatch(f -> !f.required() || blank(all.get(name(key, f.key()))) != null);
    }

    /** A field's value (secrets decrypted) when the integration is ready, else empty. */
    public Optional<String> value(String key, String field) {
        if (!ready(key)) {
            return Optional.empty();
        }
        Definition d = definition(key);
        String raw = store.all().get(name(key, field));
        FieldDef def = d.fields().stream().filter(f -> f.key().equals(field)).findFirst().orElse(null);
        if (def == null || !def.secret()) {
            String v = blank(raw);
            return Optional.ofNullable(v != null ? v : def == null ? null : def.defaultValue());
        }
        try {
            return Optional.of(cipher.decrypt(raw));
        } catch (IllegalStateException e) {
            log.warn("integration {}: stored {} can't be decrypted; re-enter it in System Settings", key, field);
            return Optional.empty();
        }
    }

    /** Reported by the connection of the current company. */
    public void setStatus(String key, String state, String error) {
        statuses.put(statusKey(key), new Status(state, error));
    }

    /** The current company's: connecting | connected | error, or null when nothing has reported. */
    public String status(String key) {
        Status s = statuses.get(statusKey(key));
        return s == null ? null : s.state();
    }

    public String lastError(String key) {
        Status s = statuses.get(statusKey(key));
        return s == null ? null : s.error();
    }

    /** Outside any company (tests, start-up) reads find nothing a company's connection reported. */
    private static String statusKey(String key) {
        return TenantContext.current().orElse("") + "/" + key;
    }

    /**
     * Where {@code key}'s OAuth sign-in comes back to. An integration names its own; a sign-in that rides on another
     * integration's app (Feishu docs on the Feishu app) uses the standard path for its key.
     */
    public static String callbackUrl(String key, String baseUrl) {
        String path = DEFINITIONS.stream().filter(d -> d.key().equals(key)).map(Definition::callbackPath)
                .findFirst().orElse(DEFINITIONS.stream().anyMatch(d -> d.key().equals(key)) ? null : OAUTH_PATH + key + "/callback");
        return path == null ? null : trimSlash(baseUrl) + path;
    }

    private static final String OAUTH_PATH = "/api/v1/oauth/";

    // --- helpers ---

    private IntegrationDto toDto(Definition d, Map<String, String> all, String baseUrl) {
        List<IntegrationDto.Field> fields = d.fields().stream().map(f -> {
            String raw = blank(all.get(name(d.key(), f.key())));
            String shown = raw != null ? raw : f.defaultValue();
            return new IntegrationDto.Field(f.key(), f.label(), f.secret(), f.secret() ? null : shown, shown != null, f.options(),
                f.required());
        }).toList();
        boolean enabled = "true".equals(all.get(name(d.key(), "enabled")));
        boolean configured = d.fields().stream().allMatch(f -> !f.required()
                || blank(all.get(name(d.key(), f.key()))) != null || f.defaultValue() != null);
        String callback = d.callbackPath(); // WeCom's ends in the company: one URL per company, in its own app
        String company = com.superagent.core.tenant.TenantContext.current().orElse(null);
        if ((WECOM.equals(d.key()) || DINGTALK.equals(d.key())) && callback != null && company != null) {
            callback = callback + "/" + company;
        }
        boolean channel = modes.isChannel(d.key());
        return new IntegrationDto(d.key(), d.name(), d.kind(), enabled, configured,
                callback == null ? null : trimSlash(baseUrl) + callback,
                enabled ? status(d.key()) : null, enabled ? lastError(d.key()) : null, fields,
                channel ? modes.mode(d.key()) : null, channel ? modes.supportedModes(d.key()) : List.of());
    }

    private static Definition definition(String key) {
        return DEFINITIONS.stream().filter(d -> d.key().equals(key)).findFirst()
                .orElseThrow(() -> new NotFoundException("No such integration: " + key));
    }

    private static String name(String key, String field) {
        return "integration." + key + "." + field;
    }

    /** A site address: http(s), without the trailing slash. */
    private static String siteUrl(String url) {
        if (!url.matches("(?i)https?://[^\\s/]+(/\\S*)?")) {
            throw new IllegalArgumentException("站点地址要以 http:// 或 https:// 开头，例如 https://wiki.example.com");
        }
        return trimSlash(url);
    }

    private static String trimSlash(String url) {
        String u = url == null ? "" : url.strip();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
