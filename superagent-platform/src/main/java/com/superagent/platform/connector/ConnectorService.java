package com.superagent.platform.connector;

import com.superagent.api.connector.ConnectorDto;
import com.superagent.api.connector.SaveConnectorRequest;
import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.connector.Connector;
import com.superagent.core.connector.ConnectorAuthMethod;
import com.superagent.core.connector.ConnectorCredential;
import com.superagent.core.connector.ConnectorCredentialStore;
import com.superagent.core.connector.ConnectorCategory;
import com.superagent.core.connector.ConnectorKind;
import com.superagent.core.connector.ConnectorStore;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.CompanyStarted;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.runtime.mcp.McpGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Connectors: how the company links to outside systems, as each employee sees them. Listed first is SuperAgent's
 * own MCP, then Feishu when its integration is enabled (it brings messages to each employee's SuperAgent; the
 * app itself is set up under System Settings), then the MCP servers an administrator added for agents
 * ({@link #mcpServersFor}). Employees authorize the ones that act with a personal identity. Secrets are
 * encrypted and never leave this service.
 */
@Service
public class ConnectorService {

    private static final Logger log = LoggerFactory.getLogger(ConnectorService.class);
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern SERVER_ID = Pattern.compile("[a-z0-9_-]{1,32}");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String DIGEST_TIME = "09:00";
    /** SuperAgent's own MCP: always handed to agent runs, shown first on the list, never editable. */
    public static final String BUILTIN_ID = "superagent";
    /** The Feishu row: shown while the Feishu integration is enabled; configured only under System Settings. */
    public static final String FEISHU_ID = "feishu";
    public static final String DINGTALK_ID = "dingtalk";
    public static final String WECOM_ID = "wecom";

    private final ConnectorStore store;
    private final ConnectorCredentialStore credentials;
    private final EventSourceStore links;
    private final ConnectorOAuthService oauth;
    private final SecretCipher cipher;
    private final McpGrants grants;
    private final IntegrationService integrations;
    private final com.superagent.core.settings.SystemSettingStore settings;
    private final ConfluenceSite confluence;
    private final JiraSite jira;
    private final SecureRandom random = new SecureRandom();
    private AuditRecorder audit; // null in tests: nothing to record

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    private void record(String actor, String action, String target, String label, String detail) {
        if (audit == null || actor == null) {
            return;
        }
        audit.record(actor, action, "connector", target, label, detail);
    }

    public ConnectorService(ConnectorStore store, ConnectorCredentialStore credentials, EventSourceStore links,
                            ConnectorOAuthService oauth, SecretCipher cipher,
                            McpGrants grants, IntegrationService integrations,
                            com.superagent.core.settings.SystemSettingStore settings, ConfluenceSite confluence,
                            JiraSite jira) {
        this.store = store;
        this.credentials = credentials;
        this.links = links;
        this.oauth = oauth;
        this.cipher = cipher;
        this.grants = grants;
        this.integrations = integrations;
        this.settings = settings;
        this.confluence = confluence;
        this.jira = jira;
    }

    public List<ConnectorDto> list(String viewer, boolean admin) {
        List<ConnectorDto> out = new ArrayList<>();
        out.add(builtin(admin));
        // Always shown, set up or not, like DingTalk: the page has one Feishu / Lark row (messages and docs together),
        // and it is where the administrator learns the app still has to be set up.
        out.add(feishuRow(viewer, admin));
        // Always shown, set up or not: the page has one DingTalk row, and it is where the administrator learns that
        // the app still has to be set up. Its tools follow the app's setup, not a switch of their own.
        out.add(messagingRow(DINGTALK_ID, "钉钉", "dingtalk", IntegrationService.DINGTALK, "clientId", EventSource.DINGTALK,
                viewer, admin));
        // Shown the same way: one WeCom row, where the administrator learns the app still has to be set up.
        out.add(messagingRow(WECOM_ID, "企业微信", "wecom", IntegrationService.WECOM, "corpId", EventSource.WECOM,
                viewer, admin));
        store.listConnectors().forEach(c -> out.add(toDto(c, viewer, admin)));
        return out;
    }

    /**
     * SuperAgent's own MCP (tasks, files, skills, automations, the team): found at startup from the port the
     * server listens on and checked by calling it, then handed to every run with a per-turn token. Listed so
     * people can see it is there and working; nothing about it can be changed.
     */
    private ConnectorDto builtin(boolean admin) {
        McpGrants.SelfStatus st = grants.selfStatus();
        String status = switch (st.state()) {
            case "ok" -> "connected";
            case "error" -> "error";
            default -> "connecting";
        };
        return new ConnectorDto(BUILTIN_ID, "SuperAgent", null, "builtin", "none", true, "http", status,
                admin ? st.error() : null, false, true, null, null, false, admin ? grants.selfUrl() : null, null,
                false, 0, null, st.checkedAt(), true, true, null, false, ConnectorCategory.SYSTEM.key(), true);
    }

    /** Feishu as an employee sees it: whether they're linked, and the code to link if matching by phone didn't. */
    private ConnectorDto feishuRow(String viewer, boolean admin) {
        return messagingRow(FEISHU_ID, "飞书 / Lark", "feishu", IntegrationService.FEISHU, "appId", EventSource.FEISHU, viewer, admin);
    }

    /** A messaging app (Feishu, DingTalk) as an employee sees it: linked or not, and their bind code. */
    private ConnectorDto messagingRow(String id, String name, String kind, String integration, String appField,
                                      String sourceType, String viewer, boolean admin) {
        boolean ready = integrations.ready(integration);
        String appId = integrations.value(integration, appField).orElse(null);
        EventSource link = links.find(viewer, sourceType).orElse(null);
        boolean linked = link != null && link.linkedTo(appId);
        int count = admin ? (int) links.list().stream()
                .filter(s -> sourceType.equals(s.type()) && s.linkedTo(appId)).count() : 0;
        return new ConnectorDto(id, name, null, kind, "none", true, "http",
                integrations.status(integration), admin ? integrations.lastError(integration) : null,
                ready, linked, null, linked || link == null ? null : link.bindCode(), false, null, null, false, count,
                null, null, true, ready, null, false, ConnectorCategory.COLLAB.key(), true);
    }

    // --- administration ---

    public ConnectorDto create(SaveConnectorRequest request, String viewer) {
        Instant now = Instant.now();
        Connector connector = validated(new Connector(UUID.randomUUID().toString(), null, null, ConnectorKind.MCP, null,
                true, null, null, null, now, now, ConnectorCategory.OTHER), request);
        requireSecret(connector, request);
        store.save(connector);
        saveCompanySecret(connector, request.secret());
        log.info("created connector {} ({})", connector.id(), connector.name());
        record(viewer, "connector.create", connector.id(), connector.name(), "created");
        return toDto(connector, viewer, true);
    }

    /** Adds a Jira connector: Cloud (Atlassian's remote MCP, OAuth) or Data Center (mcp-atlassian, personal access token). */
    public ConnectorDto createJira(JiraConnectorRequest r, String viewer) {
        String product = r.product() == null ? "" : r.product().strip();
        if (!JiraSite.CLOUD.equals(product) && !JiraSite.DC.equals(product)) {
            throw new IllegalArgumentException("Jira 类型要选 Cloud 或 Data Center");
        }
        Instant now = Instant.now();
        String id = product + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Connector c = jiraConnector(id, product, r.name(), r.description(), r.siteUrl(), r.enabled() == null || r.enabled(),
                now, now, categoryOr(r.category(), ConnectorCategory.OTHER));
        store.save(c);
        log.info("created connector {} ({})", c.id(), c.name());
        record(viewer, "connector.create", c.id(), c.name(), "jira " + product);
        return toDto(c, viewer, true);
    }

    /** A Jira connector runs the one way its product does; only its name, description, site and on/off are the admin's. */
    private static Connector jiraConnector(String id, String product, String name, String description, String site,
                                           boolean enabled, Instant created, Instant now, ConnectorCategory category) {
        boolean cloud = JiraSite.CLOUD.equals(product);
        String s = blank(site);
        return new Connector(id, cleanName(name, "Jira"), blank(description), ConnectorKind.MCP,
                cloud ? ConnectorAuthMethod.OAUTH : ConnectorAuthMethod.PERSONAL_TOKEN, enabled,
                cloud ? ConnectorTransport.HTTP : ConnectorTransport.STDIO,
                cloud ? JIRA_CLOUD_MCP_URL
                        : JiraSite.endpointFor(s == null ? "" : JiraSite.normalize(s), MCP_ATLASSIAN_COMMAND),
                cloud ? null : "JIRA_PERSONAL_TOKEN", created, now, category);
    }

    private ConnectorDto updateJira(Connector existing, SaveConnectorRequest r, String viewer) {
        String product = JiraSite.productOf(existing.id());
        String oldSite = JiraSite.siteOf(existing.endpoint());
        Connector updated = jiraConnector(existing.id(), product, r.name(), r.description(),
                r.endpoint() != null ? r.endpoint() : oldSite, r.enabled() == null ? existing.enabled() : r.enabled(),
                existing.createdAt(), Instant.now(), categoryOr(r.category(), existing.category()));
        if (!java.util.Objects.equals(JiraSite.siteOf(updated.endpoint()), oldSite)) {
            credentials.deleteAll(existing.id()); // tokens made on another Jira no longer apply
        }
        store.save(updated);
        record(viewer, "connector.update", updated.id(), updated.name(), "jira updated");
        return toDto(updated, viewer, true);
    }

    public ConnectorDto update(String id, SaveConnectorRequest request, String viewer) {
        Connector existing = require(id);
        requireOwn(id);
        if (JiraSite.productOf(id) != null) {
            return updateJira(existing, request, viewer);
        }
        Connector updated = validated(existing, request);
        if (updated.authMethod() != existing.authMethod()) {
            credentials.deleteAll(id); // authorizations made for another method no longer apply
        }
        if (blank(request.secret()) == null && credentials.find(id, ConnectorCredential.COMPANY).isEmpty()) {
            requireSecret(updated, request);
        }
        store.save(updated);
        saveCompanySecret(updated, request.secret());
        record(viewer, "connector.update", updated.id(), updated.name(), "updated");
        return toDto(updated, viewer, true);
    }

    public void delete(String id) {
        delete(id, null);
    }

    /** {@code actor}: who removed it. */
    public void delete(String id, String actor) {
        Connector existing = require(id);
        if (JIRA_CLOUD_DEFAULT_ID.equals(id) || JIRA_DC_DEFAULT_ID.equals(id)) {
            throw new com.superagent.core.error.ForbiddenException("默认的 Jira 连接不能删除，只能停用");
        }
        requireOwn(id);
        store.delete(id);
        credentials.deleteAll(id);
        revokeGrants(existing);
        record(actor, "connector.delete", id, existing.name(), "deleted");
    }

    /** Live MCP grants offering this connector's tools end at once (the connector proxy also checks on every call). */
    private void revokeGrants(Connector c) {
        if (grants != null) {
            grants.revokeOffering(serverName(c));
        }
    }

    private static String serverName(Connector c) {
        return SERVER_ID.matcher(c.id()).matches() && !"superagent".equals(c.id())
                ? c.id() : "c_" + c.id().replace("-", "").substring(0, Math.min(12, c.id().replace("-", "").length()));
    }


    // --- an employee's own authorization ---

    /** Saves the viewer's personal token for a connector that acts with each employee's own identity. */
    public ConnectorDto authorize(String id, String viewer, String token, boolean admin) {
        return authorize(id, viewer, token, null, admin);
    }

    /**
     * {@code account}: the name that goes with the token where the service needs one (Confluence Cloud: the email).
     * A Confluence token is checked against the site first, so a wrong one is caught here rather than in a run.
     */
    public ConnectorDto authorize(String id, String viewer, String token, String account, boolean admin) {
        Connector c = require(id);
        if (c.authMethod() != ConnectorAuthMethod.PERSONAL_TOKEN && c.authMethod() != ConnectorAuthMethod.SHARED_AND_PERSONAL) {
            throw new IllegalArgumentException("This connector doesn't take a personal token");
        }
        if (blank(token) == null) {
            throw new IllegalArgumentException("Token is required");
        }
        String label = null;
        if (GITLAB_ID.equals(id)) {
            // The token is only ever sent to the GitLab it was made on: the address is checked here and kept with it.
            label = GitLabSite.verify(blank(account), token.strip());
        } else if (JiraSite.DC.equals(JiraSite.productOf(id))) {
            String site = JiraSite.siteOf(c.endpoint());
            if (site == null || site.isBlank()) {
                throw new IllegalArgumentException("管理员还没在连接配置里填 Jira 地址");
            }
            label = jira.verify(site, token.strip());
        } else if (CONFLUENCE_ID.equals(id)) {
            String site = confluenceSite().orElseThrow(() ->
                    new IllegalArgumentException("管理员还没在系统设置里填 Confluence 的地址"));
            label = confluence.verify(site, blank(account), token.strip());
        }
        credentials.save(new ConnectorCredential(id, viewer, cipher.encrypt(token.strip()), label, Instant.now()));
        return toDto(c, viewer, admin);
    }

    /**
     * A departure (or a disabled account) removes every personal credential the person held: nothing of theirs
     * keeps a way into an outside system. The company's own credentials are untouched.
     */
    @org.springframework.context.event.EventListener
    public void onLeft(com.superagent.core.tenant.EmployeeLeft left) {
        com.superagent.core.tenant.TenantContext.run(left.companyId(), () -> {
            credentials.deleteByOwner(left.userId());
            record(com.superagent.core.audit.AuditRecorder.SYSTEM, "connector.credential.delete_all", "user",
                    left.userId(), "employee left: personal credentials removed");
        });
    }

    public ConnectorDto revoke(String id, String viewer, boolean admin) {
        Connector c = require(id);
        if (!c.authMethod().personal()) {
            throw new IllegalArgumentException("Nothing to revoke for this connector");
        }
        credentials.delete(id, viewer);
        revokeGrants(c);
        return toDto(c, viewer, admin);
    }

    /** A fresh code the viewer sends the company Feishu bot ("绑定 XXXX") to link themselves when matching by phone didn't. */
    public ConnectorDto newBindCode(String id, String viewer, boolean admin) {
        ConnectorDto row = messagingRowFor(id, viewer, admin);
        if (row == null || !integrations.ready(messagingIntegration(id))) {
            throw new IllegalArgumentException("Binding is only for Feishu, DingTalk or WeCom, once enabled in System Settings");
        }
        String code = bindCode();
        String type = messagingType(id);
        links.save(links.find(viewer, type).map(s -> s.withBindCode(code))
                .orElseGet(() -> EventSource.create(viewer, type, null, null, code, DIGEST_TIME,
                        ZONE.getId(), LocalDate.now(ZONE))));
        return messagingRowFor(id, viewer, admin);
    }

    /** The messaging app's row, or null when {@code id} isn't one. */
    private ConnectorDto messagingRowFor(String id, String viewer, boolean admin) {
        return switch (id == null ? "" : id) {
            case FEISHU_ID -> feishuRow(viewer, admin);
            case DINGTALK_ID -> messagingRow(DINGTALK_ID, "钉钉", "dingtalk", IntegrationService.DINGTALK, "clientId",
                    EventSource.DINGTALK, viewer, admin);
            case WECOM_ID -> messagingRow(WECOM_ID, "企业微信", "wecom", IntegrationService.WECOM, "corpId",
                    EventSource.WECOM, viewer, admin);
            default -> null;
        };
    }

    private static String messagingIntegration(String id) {
        return switch (id == null ? "" : id) {
            case FEISHU_ID -> IntegrationService.FEISHU;
            case DINGTALK_ID -> IntegrationService.DINGTALK;
            case WECOM_ID -> IntegrationService.WECOM;
            default -> throw new IllegalArgumentException("Not a messaging connector: " + id);
        };
    }

    private static String messagingType(String id) {
        return switch (id == null ? "" : id) {
            case FEISHU_ID -> EventSource.FEISHU;
            case DINGTALK_ID -> EventSource.DINGTALK;
            case WECOM_ID -> EventSource.WECOM;
            default -> throw new IllegalArgumentException("Not a messaging connector: " + id);
        };
    }

    // --- what agent runs use ---

    /**
     * The MCP servers an agent working for {@code owner} gets: every enabled MCP connector whose
     * authorization is in place (the company's token, or the owner's own). Ones the owner hasn't
     * authorized are left out rather than failing the run.
     */
    public List<McpServerSpec> mcpServersFor(String owner) {
        List<McpServerSpec> out = new ArrayList<>();
        for (Connector c : store.listConnectors()) {
            if (!OWN_TOOLS.contains(c.id())) {
                specFor(c, owner, false).ifPresent(out::add);
            }
        }
        return out;
    }

    /**
     * The connector proxies {@code owner}'s agents get (server name → connector id): each usable connector as one
     * entry of the CLI's MCP config pointing at {@code /mcp/connector/<id>}, with the run's token and no external
     * secret (docs/superagent-agent-security.html §5.3).
     */
    public List<String[]> proxyTargets(String owner) {
        List<String[]> out = new ArrayList<>();
        for (Connector c : store.listConnectors()) {
            if (!OWN_TOOLS.contains(c.id())) {
                specFor(c, owner, false).ifPresent(s -> out.add(new String[]{s.name(), c.id()}));
            }
        }
        return out;
    }

    /** Whether {@code owner}'s calls for this connector go out with the company's shared token. */
    public boolean usesSharedCredential(String id, String owner) {
        return store.findConnector(id)
                .map(c -> credentialOwner(c, owner, false).map(ConnectorCredential.COMPANY::equals).orElse(true))
                .orElse(true);
    }

    /** The MCP server {@code owner}'s agents would get for this connector; empty while it isn't usable for them. */
    public Optional<McpServerSpec> specFor(String id, String owner) {
        return store.findConnector(id).flatMap(c -> specFor(c, owner, false));
    }

    /** Connectors {@code owner}'s agents can use now, and enabled ones that still need their authorization. */
    public record AgentConnectors(List<String> ready, List<AgentConnectors.Missing> unauthorized) {
        /** {@code setUp} is false when an administrator hasn't configured the connector's app yet. */
        public record Missing(String name, boolean setUp) {
        }
    }

    public AgentConnectors agentConnectors(String owner) {
        if (owner == null) {
            return new AgentConnectors(List.of(), List.of());
        }
        List<String> ready = new ArrayList<>();
        List<AgentConnectors.Missing> unauthorized = new ArrayList<>();
        for (Connector c : store.listConnectors()) {
            if (c.kind() != ConnectorKind.MCP) {
                continue;
            }
            boolean followsTheApp = DINGTALK_TOOLS_ID.equals(c.id());
            if (!followsTheApp && !c.enabled()) {
                continue;
            }
            boolean usable = OWN_TOOLS.contains(c.id())
                    ? integrations.ready(IntegrationService.FEISHU) && userToken(c.id(), owner).isPresent()
                    : specFor(c, owner, false).isPresent();
            if (usable) {
                ready.add(c.name());
            } else if (c.authMethod().personal()) {
                unauthorized.add(new AgentConnectors.Missing(c.name(), setUp(c)));
            }
        }
        return new AgentConnectors(List.copyOf(ready), List.copyOf(unauthorized));
    }

    /**
     * The paragraph an agent's system prompt gets about its user's connectors: what works now and what the user still
     * has to authorize (or an administrator has to set up). Null when there is nothing to say.
     */
    public String agentPrompt(String owner) {
        return agentPrompt(owner, true);
    }

    /** {@code toolsAttached}: false for a round that carries no connector tools (e.g. untrusted channel input). */
    public String agentPrompt(String owner, boolean toolsAttached) {
        AgentConnectors facts = agentConnectors(owner);
        if (facts.ready().isEmpty() && facts.unauthorized().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("## 用户的连接\n");
        if (!facts.ready().isEmpty()) {
            sb.append(toolsAttached ? "- 已连接，工具已挂在你的工具列表里，可直接使用：" : "- 已连接（本轮没有挂这些工具，不要调用）：")
                    .append(names(facts.ready())).append("\n");
        }
        List<String> authorize = facts.unauthorized().stream().filter(m -> m.setUp()).map(AgentConnectors.Missing::name).toList();
        List<String> admin = facts.unauthorized().stream().filter(m -> !m.setUp()).map(AgentConnectors.Missing::name).toList();
        if (!authorize.isEmpty()) {
            sb.append("- 还没授权：").append(names(authorize))
                    .append("。用户要用到其中某个连接（查仓库、看文档等）时，告诉用户到左侧导航的「连接」页点对应连接的「授权」，")
                    .append("授权后就能用；不要说已经连上，也不要改用别的方式绕过。\n");
        }
        if (!admin.isEmpty()) {
            sb.append("- 暂未开通（需管理员先在系统设置里配置该应用）：").append(names(admin))
                    .append("。用户要用到时，请用户联系管理员配置。\n");
        }
        return sb.toString().stripTrailing();
    }

    private static String names(List<String> values) {
        return values.stream().map(n -> n == null ? "" : n.replaceAll("[\\r\\n]+", " ").strip())
                .filter(n -> !n.isEmpty()).distinct().collect(Collectors.joining("、"));
    }

    /**
     * Reading an external system on {@code viewer}'s behalf: their own authorization first, the company's as fallback.
     * Empty when neither is in place.
     */
    public Optional<McpServerSpec> specForRead(String id, String viewer) {
        return store.findConnector(id).flatMap(c -> specFor(c, viewer, true));
    }

    /**
     * Writing to an external system: only with {@code viewer}'s own authorization, never the company's shared one, so
     * the far side records who really did it. Empty when the viewer hasn't authorized.
     */
    public Optional<McpServerSpec> specForWrite(String id, String viewer) {
        return store.findConnector(id).flatMap(c -> specFor(c, viewer, false));
    }

    /**
     * A connector the company added itself as an MCP server (the "added by us" half of the MCP list): not SuperAgent's
     * built-in one, the messaging apps, or the external services the connector page owns (Jira, GitLab…).
     */
    public boolean ownMcpServer(String id) {
        if (id == null || id.isBlank() || BUILTIN_ID.equals(id) || isSystem(id) || JiraSite.productOf(id) != null
                || FEISHU_ID.equals(id) || DINGTALK_ID.equals(id) || WECOM_ID.equals(id)) {
            return false;
        }
        return store.findConnector(id).isPresent();
    }

    /** An MCP-list server each employee authorizes with their own account (a connector-backed knowledge base needs this). */
    public boolean personalMcpServer(String id) {
        return ownMcpServer(id) && store.findConnector(id).map(c -> c.authMethod().personal()).orElse(false);
    }

    /** Requirement management platforms a company's external requirement software may be: Jira (Cloud / Data Center) and Confluence. */
    public static boolean requirementPlatform(String id) {
        return id != null && (CONFLUENCE_ID.equals(id) || JiraSite.productOf(id) != null);
    }

    /** How this connector authenticates, for a caller deciding who may read or write through it. */
    public Optional<ConnectorAuthMethod> authMethod(String id) {
        return store.findConnector(id).map(Connector::authMethod);
    }

    /** The connector's name, for "请先授权 xx" and the admin page. */
    public Optional<String> connectorName(String id) {
        return store.findConnector(id).map(Connector::name);
    }

    private Optional<McpServerSpec> specFor(Connector c, String owner, boolean companyFallback) {
        // The DingTalk tools are part of the company's DingTalk app, not a switch of their own: once the app is set
        // up (System Settings → integrations) every agent has them, so the page shows one DingTalk row to configure once.
        boolean followsTheApp = DINGTALK_TOOLS_ID.equals(c.id());
        if (c.kind() != ConnectorKind.MCP || c.endpoint() == null || (!followsTheApp && !c.enabled())) {
            return Optional.empty();
        }
        if (followsTheApp && !integrations.ready(IntegrationService.DINGTALK)) {
            return Optional.empty(); // nothing to run it with until the app is set up
        }
        if (c.authMethod() == ConnectorAuthMethod.OAUTH && !oauth.isConfigured(oauth.providerFor(c.id()))) {
            return Optional.empty(); // its app is switched off under System Settings
        }
        String token = null;
        if (c.authMethod() != ConnectorAuthMethod.NONE) {
            Optional<String> who = credentialOwner(c, owner, companyFallback);
            if (who.isEmpty()) {
                return Optional.empty();
            }
            Optional<ConnectorCredential> cred = credentials.find(c.id(), who.get());
            if (cred.isEmpty()) {
                return Optional.empty();
            }
            // OAuth tokens may expire (Gitee's after a day): the OAuth service renews them first.
            Optional<String> usable = c.authMethod() == ConnectorAuthMethod.OAUTH ? oauth.accessToken(cred.get())
                    : decrypt(c, cred.get());
            if (usable.isEmpty()) {
                return Optional.empty();
            }
            token = usable.get();
        }
        McpServerSpec spec = spec(c, token);
        if (JiraSite.DC.equals(JiraSite.productOf(c.id()))) {
            String site = JiraSite.siteOf(c.endpoint());
            if (site == null || site.isBlank() || token == null) {
                return Optional.empty();
            }
            // The site rides in the endpoint only to be stored; the server is started with the plain command.
            spec = new McpServerSpec(spec.name(), spec.transport(), null, Map.of(), "uvx",
                    List.of(MCP_ATLASSIAN_COMMAND.substring("uvx ".length())), JiraSite.env(site, token));
        }
        if (CONFLUENCE_ID.equals(c.id())) {
            Optional<String> site = confluenceSite();
            if (site.isEmpty()) {
                return Optional.empty(); // the site isn't set under System Settings
            }
            String account = credentials.find(c.id(), owner).map(ConnectorCredential::accountLabel).orElse(null);
            spec = new McpServerSpec(spec.name(), spec.transport(), spec.url(), spec.headers(), spec.command(), spec.args(),
                    ConfluenceSite.env(site.get(), account, token));
        }
        if (DINGTALK_TOOLS_ID.equals(c.id())) {
            Map<String, String> env = new LinkedHashMap<>(spec.env());
            env.put("DINGTALK_Client_ID", integrations.value(IntegrationService.DINGTALK, "clientId").orElse(""));
            env.put("DINGTALK_Client_Secret", integrations.value(IntegrationService.DINGTALK, "clientSecret").orElse(""));
            env.put("ACTIVE_PROFILES", DINGTALK_PROFILES);
            spec = new McpServerSpec(spec.name(), spec.transport(), spec.url(), spec.headers(), spec.command(), spec.args(), env);
        }
        return Optional.of(spec);
    }

    /**
     * Whose stored credential this call uses: personal-first, falling back to the company's own only when the caller
     * asked for it (a requirement source reading on someone's behalf); the company's alone for a shared-token
     * connector. Empty when the one it needs isn't there.
     */
    private Optional<String> credentialOwner(Connector c, String owner, boolean companyFallback) {
        return switch (c.authMethod()) {
            case NONE -> Optional.of(ConnectorCredential.COMPANY);
            case SHARED_TOKEN -> Optional.of(ConnectorCredential.COMPANY);
            case PERSONAL_TOKEN, OAUTH -> blank(owner) == null ? Optional.empty() : Optional.of(owner);
            case SHARED_AND_PERSONAL -> {
                boolean personal = blank(owner) != null && credentials.find(c.id(), owner).isPresent();
                if (personal) {
                    yield Optional.of(owner);
                }
                yield companyFallback ? Optional.of(ConnectorCredential.COMPANY) : Optional.empty();
            }
        };
    }

    /** Whether the viewer has authorized a connector that needs their own authorization. */
    public boolean authorizedBy(String id, String viewer) {
        return credentials.find(id, viewer).isPresent();
    }

    private Optional<String> decrypt(Connector c, ConnectorCredential cred) {
        try {
            return Optional.of(cipher.decrypt(cred.secretCipher()));
        } catch (IllegalStateException e) {
            log.warn("connector {}: stored token can't be decrypted, skipping it", c.id());
            return Optional.empty();
        }
    }

    /** The tool allowlist entries that let an agent call every tool of these servers. */
    public static List<String> toolPatterns(List<McpServerSpec> servers) {
        return servers.stream().map(s -> "mcp__" + s.name()).toList();
    }

    private static McpServerSpec spec(Connector c, String token) {
        String name = serverName(c);
        if (c.transport() == ConnectorTransport.STDIO) {
            List<String> parts = Arrays.stream(c.endpoint().strip().split("\\s+")).toList();
            Map<String, String> env = token != null && c.tokenEnv() != null ? Map.of(c.tokenEnv(), token) : Map.of();
            return new McpServerSpec(name, c.transport(), null, Map.of(), parts.get(0), parts.subList(1, parts.size()), env);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (token != null) {
            headers.put("Authorization", "Bearer " + token);
        }
        return new McpServerSpec(name, c.transport(), c.endpoint(), headers, null, List.of(), Map.of());
    }

    // --- validation ---

    /** {@code base} with the request applied; the kind never changes after creation. */
    private Connector validated(Connector base, SaveConnectorRequest r) {
        boolean enabled = r.enabled() == null ? base.enabled() : r.enabled();
        Instant now = Instant.now();
        ConnectorAuthMethod method = parse(ConnectorAuthMethod.class, r.authMethod(), ConnectorAuthMethod.NONE);
        if (method == ConnectorAuthMethod.OAUTH && oauth.providerFor(base.id()) == null) {
            throw new IllegalArgumentException("OAuth is only available for built-in connectors");
        }
        ConnectorTransport transport = parse(ConnectorTransport.class, r.transport(), ConnectorTransport.STDIO);
        String endpoint = blank(r.endpoint());
        if (endpoint == null) {
            throw new IllegalArgumentException(transport == ConnectorTransport.STDIO ? "Command is required" : "URL is required");
        }
        if (transport != ConnectorTransport.STDIO && !endpoint.matches("(?i)https?://\\S+")) {
            throw new IllegalArgumentException("URL must start with http:// or https://");
        }
        String tokenEnv = blank(r.tokenEnv());
        if (transport == ConnectorTransport.STDIO && method != ConnectorAuthMethod.NONE) {
            if (tokenEnv == null || !ENV_NAME.matcher(tokenEnv).matches()) {
                throw new IllegalArgumentException("A stdio server needs the name of the environment variable it reads its token from");
            }
        } else {
            tokenEnv = null;
        }
        ConnectorCategory category = categoryOr(r.category(), base.category());
        boolean required = r.required() == null ? base.required() : r.required();
        return new Connector(base.id(), cleanName(r.name(), "MCP"), blank(r.description()), ConnectorKind.MCP, method,
                enabled, transport, endpoint, tokenEnv, base.createdAt(), now, category, required);
    }

    private void requireSecret(Connector c, SaveConnectorRequest r) {
        if (blank(r.secret()) != null) {
            return;
        }
        if (c.authMethod() == ConnectorAuthMethod.SHARED_TOKEN || c.authMethod() == ConnectorAuthMethod.SHARED_AND_PERSONAL) {
            throw new IllegalArgumentException("Token is required");
        }
    }

    private void saveCompanySecret(Connector c, String secret) {
        if ((c.authMethod() == ConnectorAuthMethod.SHARED_TOKEN || c.authMethod() == ConnectorAuthMethod.SHARED_AND_PERSONAL)
                && blank(secret) != null) {
            credentials.save(new ConnectorCredential(c.id(), ConnectorCredential.COMPANY, cipher.encrypt(secret.strip()),
                    null, Instant.now()));
        }
    }

    Connector require(String id) {
        if (BUILTIN_ID.equals(id)) {
            throw new ForbiddenException("SuperAgent's own connector is built in and can't be changed");
        }
        if (FEISHU_ID.equals(id) || DINGTALK_ID.equals(id) || WECOM_ID.equals(id)) {
            throw new ForbiddenException("This messaging app is set up under System Settings → integrations");
        }
        return store.findConnector(id).orElseThrow(() -> new ConnectorNotFoundException(id));
    }

    // --- seeding ---

    /**
     * A fresh install offers GitHub; every install gets Gitee once (its official remote MCP server). Both are
     * authorized by each employee with their own account. A built-in an administrator deleted stays deleted.
     */
    @EventListener(CompanyStarted.class)
    void seedDefaults() {
        Instant now = Instant.now();
        if (store.listConnectors().isEmpty()) {
            store.save(new Connector(ConnectorOAuthService.GITHUB, "GitHub",
                    "Repositories, issues and pull requests via the official GitHub MCP server.", ConnectorKind.MCP,
                    ConnectorAuthMethod.OAUTH, true, ConnectorTransport.STDIO, "npx -y @modelcontextprotocol/server-github",
                    "GITHUB_PERSONAL_ACCESS_TOKEN", now, now, ConnectorCategory.CODE));
            log.info("seeded the GitHub connector");
        }
        String giteeSeeded = "connector.seeded." + ConnectorOAuthService.GITEE;
        if (!"true".equals(settings.all().get(giteeSeeded))) {
            if (store.findConnector(ConnectorOAuthService.GITEE).isEmpty()) {
                store.save(new Connector(ConnectorOAuthService.GITEE, "Gitee（码云）",
                        "仓库、Issue、Pull Request、发行版，通过 Gitee 官方的远程 MCP 服务。", ConnectorKind.MCP,
                        ConnectorAuthMethod.OAUTH, true, ConnectorTransport.HTTP, GITEE_MCP_URL, null, now, now,
                        ConnectorCategory.CODE));
                log.info("seeded the Gitee connector");
            }
            settings.put(giteeSeeded, "true");
        }
        seedOnce(FEISHU_DOCS_ID, new Connector(FEISHU_DOCS_ID, "飞书 / Lark 文档",
                "以员工本人身份搜索、阅读、新建和修改飞书 / Lark 云文档（新版文档）。用公司的飞书应用登录，无需另建应用。",
                ConnectorKind.MCP, ConnectorAuthMethod.OAUTH, true, ConnectorTransport.HTTP, null, null, now, now,
                ConnectorCategory.DOCS));
        seedOnce(NOTION_ID, new Connector(NOTION_ID, "Notion",
                "员工连接自己的 Notion 工作区（授权时选择共享哪些页面），通过 Notion 官方 MCP 服务读写页面和数据库。",
                ConnectorKind.MCP, ConnectorAuthMethod.OAUTH, true, ConnectorTransport.STDIO,
                "npx -y @notionhq/notion-mcp-server", "NOTION_TOKEN", now, now, ConnectorCategory.DOCS));
        seedOnce(CONFLUENCE_ID, new Connector(CONFLUENCE_ID, "Confluence",
                "以员工本人身份搜索、阅读、新建和修改 Confluence 页面（公司自建版和 Cloud 都支持）。管理员在系统设置里填站点地址，员工用自己的令牌授权。",
                ConnectorKind.MCP, ConnectorAuthMethod.PERSONAL_TOKEN, true, ConnectorTransport.STDIO, CONFLUENCE_COMMAND,
                "CONFLUENCE_PERSONAL_TOKEN", now, now, ConnectorCategory.DOCS));
        // Each employee's own GitLab token (any host: the company's own GitLab or gitlab.com). Coding tasks push their
        // branch and open the merge request with it, as that employee; it starts no MCP server of its own.
        seedOnce(GITLAB_ID, new Connector(GITLAB_ID, "GitLab",
                "任务用你自己的 GitLab 身份推送分支、创建 Merge Request（公司自建的 GitLab 和 gitlab.com 都行）。"
                        + "在 GitLab 的「偏好设置 → 访问令牌」里建一个带 api、write_repository 权限的个人访问令牌，粘贴到这里。",
                ConnectorKind.MCP, ConnectorAuthMethod.PERSONAL_TOKEN, true, ConnectorTransport.HTTP, null, null, now, now,
                ConnectorCategory.CODE));
        backfillCategories();
        // App identity, not each employee's: off until an administrator turns it on knowingly.
        seedOnce(DINGTALK_TOOLS_ID, new Connector(DINGTALK_TOOLS_ID, "钉钉工具",
                "钉钉官方 MCP：通讯录、日程、待办、日志。以公司钉钉应用的身份调用，所有员工的 Agent 共用这个身份，开启前请确认应用权限。",
                ConnectorKind.MCP, ConnectorAuthMethod.NONE, false, ConnectorTransport.STDIO, DINGTALK_TOOLS_COMMAND, null, now,
                now, ConnectorCategory.COLLAB));
        // The two Jira offerings are external services every company is offered by default: Cloud works as shipped,
        // Data Center waits for the administrator to fill in the site.
        seedOnce(JIRA_CLOUD_DEFAULT_ID, jiraConnector(JIRA_CLOUD_DEFAULT_ID, JiraSite.CLOUD, "Jira Cloud",
                "Atlassian 官方远程 MCP：以员工本人身份访问 Jira Cloud 的项目与事务。", null, true, now, now,
                ConnectorCategory.OTHER));
        seedOnce(JIRA_DC_DEFAULT_ID, jiraConnector(JIRA_DC_DEFAULT_ID, JiraSite.DC, "Jira Data Center",
                "公司自建 Jira（Server / Data Center）：管理员填好地址，员工用自己的个人访问令牌授权。", null, true, now,
                now, ConnectorCategory.OTHER));
    }

    /**
     * The shipped connectors' categories, for tables from before categories existed (their column reads OTHER). Only
     * fills in where nothing was chosen yet: a category an administrator picked is kept.
     */
    private void backfillCategories() {
        Map<String, ConnectorCategory> known = Map.of(
                ConnectorOAuthService.GITHUB, ConnectorCategory.CODE,
                ConnectorOAuthService.GITEE, ConnectorCategory.CODE,
                GITLAB_ID, ConnectorCategory.CODE,
                FEISHU_DOCS_ID, ConnectorCategory.DOCS,
                NOTION_ID, ConnectorCategory.DOCS,
                CONFLUENCE_ID, ConnectorCategory.DOCS,
                DINGTALK_TOOLS_ID, ConnectorCategory.COLLAB);
        known.forEach((id, category) -> store.findConnector(id)
                .filter(c -> c.category() == ConnectorCategory.OTHER)
                .ifPresent(c -> store.save(new Connector(c.id(), c.name(), c.description(), c.kind(), c.authMethod(),
                        c.enabled(), c.transport(), c.endpoint(), c.tokenEnv(), c.createdAt(), c.updatedAt(), category))));
    }

    /** The connectors the system ships: an administrator can turn them on or off, nothing else. */
    static final java.util.Set<String> SYSTEM_IDS = java.util.Set.of(ConnectorOAuthService.GITHUB,
            ConnectorOAuthService.GITEE, FeishuDocsOAuthClient.KEY, NotionOAuthClient.KEY, "dingtalk-tools", "confluence",
            "gitlab");

    static boolean isSystem(String id) {
        return SYSTEM_IDS.contains(id);
    }

    private static void requireOwn(String id) {
        if (isSystem(id)) {
            throw new com.superagent.core.error.ForbiddenException("系统自带的连接不能编辑或删除，只能启用或停用");
        }
    }

    /** Turns a connector on or off: the one thing that can be changed about a system connector. */
    public ConnectorDto setEnabled(String id, boolean enabled, String viewer) {
        Connector c = require(id);
        Connector next = new Connector(c.id(), c.name(), c.description(), c.kind(), c.authMethod(), enabled, c.transport(),
                c.endpoint(), c.tokenEnv(), c.createdAt(), Instant.now(), c.category());
        store.save(next);
        if (!enabled) {
            revokeGrants(next);
        }
        log.info("connector {} {}", id, enabled ? "enabled" : "disabled");
        record(viewer, enabled ? "connector.enable" : "connector.disable", next.id(), next.name(), "enabled=" + enabled);
        return toDto(next, viewer, true);
    }

    /** Adds a built-in connector the first time this install sees it; one an administrator deleted stays deleted. */
    private void seedOnce(String id, Connector connector) {
        String flag = "connector.seeded." + id;
        if (!"true".equals(settings.all().get(flag))) {
            if (store.findConnector(id).isEmpty()) {
                store.save(connector);
                log.info("seeded the {} connector", id);
            }
            settings.put(flag, "true");
        }
    }

    /** The Jira connectors every company gets by default (one per product); the MCP list does not show them. */
    public static final String JIRA_CLOUD_DEFAULT_ID = JiraSite.CLOUD + "-default";
    public static final String JIRA_DC_DEFAULT_ID = JiraSite.DC + "-default";
    public static final String FEISHU_DOCS_ID = FeishuDocsOAuthClient.KEY;
    public static final String NOTION_ID = NotionOAuthClient.KEY;
    public static final String DINGTALK_TOOLS_ID = "dingtalk-tools";
    public static final String CONFLUENCE_ID = "confluence";
    public static final String GITLAB_ID = "gitlab";
    /** mcp-atlassian (Confluence and Jira, Cloud and self-hosted), pinned: run by uv, which fetches it on first use. */
    static final String MCP_ATLASSIAN_COMMAND = "uvx mcp-atlassian@0.23.1";
    static final String CONFLUENCE_COMMAND = MCP_ATLASSIAN_COMMAND;
    /** Atlassian's official remote MCP server (v2); it takes the employee's OAuth token as {@code Authorization: Bearer}. */
    static final String JIRA_CLOUD_MCP_URL = "https://mcp.atlassian.com/v2/mcp";
    static final String DINGTALK_TOOLS_COMMAND = "npx -y dingtalk-mcp@latest";
    /** DingTalk's official MCP server: which of its tool groups agents get. */
    static final String DINGTALK_PROFILES = "dingtalk-contacts,dingtalk-department,dingtalk-calendar,dingtalk-tasks,dingtalk-report";

    /**
     * Connectors whose tools SuperAgent serves itself (an employee's authorization is all they hold), so they are
     * never started as an MCP server of their own.
     */
    private static final java.util.Set<String> OWN_TOOLS = java.util.Set.of(FEISHU_DOCS_ID);

    /**
     * The address an employee's authorization of a connector is bound to (GitLab: the site its token was made on), so a
     * caller never sends that token anywhere else.
     */
    public Optional<String> authorizedSite(String connectorId, String owner) {
        return credentials.find(connectorId, owner).map(ConnectorCredential::accountLabel).filter(s -> !s.isBlank());
    }

    /** The employee's usable token for a connector they authorized themselves (renewed first if it's about to expire). */
    public Optional<String> userToken(String connectorId, String owner) {
        return store.findConnector(connectorId).filter(Connector::enabled)
                .flatMap(c -> credentials.find(connectorId, owner))
                .flatMap(oauth::accessToken);
    }

    /** Gitee's hosted MCP server; it takes the employee's token as {@code Authorization: Bearer}. */
    static final String GITEE_MCP_URL = "https://api.gitee.com/mcp";

    // --- mapping ---

    private ConnectorDto toDto(Connector c, String viewer, boolean admin) {
        boolean needs;
        boolean authorized;
        String account = null;
        int authorizedCount = 0;
        if (c.authMethod().personal()) {
            needs = true;
            Optional<ConnectorCredential> mine = credentials.find(c.id(), viewer);
            authorized = mine.isPresent();
            account = mine.map(ConnectorCredential::accountLabel).orElse(null);
            if (admin) {
                authorizedCount = (int) credentials.list(c.id()).stream()
                        .filter(x -> !ConnectorCredential.COMPANY.equals(x.owner())).count();
            }
        } else {
            needs = false;
            authorized = c.authMethod() == ConnectorAuthMethod.NONE
                    || credentials.find(c.id(), ConnectorCredential.COMPANY).isPresent();
        }
        boolean secretSet = admin && credentials.find(c.id(), ConnectorCredential.COMPANY).isPresent();
        return new ConnectorDto(c.id(), c.name(), c.description(), lower(c.kind()), lower(c.authMethod()), c.enabled(),
                lower(c.transport()), null, null, needs, authorized, account, null,
                c.authMethod() == ConnectorAuthMethod.OAUTH && oauth.isConfigured(oauth.providerFor(c.id())),
                admin ? c.endpoint() : null, admin ? c.tokenEnv() : null, secretSet,
                authorizedCount, c.createdAt(), c.updatedAt(), isSystem(c.id()), setUp(c),
                CONFLUENCE_ID.equals(c.id()) ? confluenceSite().orElse(null) : JiraSite.siteOf(c.endpoint()),
                CONFLUENCE_ID.equals(c.id()) && confluenceSite().map(ConfluenceSite::isCloud).orElse(false)
                        || GITLAB_ID.equals(c.id()),
                c.category().key(), c.required());
    }

    /** Whether employees can authorize yet: the OAuth app or the Confluence site is set up under System Settings. */
    private boolean setUp(Connector c) {
        if (c.authMethod() == ConnectorAuthMethod.OAUTH) {
            return oauth.isConfigured(oauth.providerFor(c.id()));
        }
        if (JiraSite.DC.equals(JiraSite.productOf(c.id()))) {
            String site = JiraSite.siteOf(c.endpoint());
            return site != null && !site.isBlank();
        }
        return !CONFLUENCE_ID.equals(c.id()) || confluenceSite().isPresent();
    }

    private Optional<String> confluenceSite() {
        return integrations.value(IntegrationService.CONFLUENCE, "url");
    }

    // --- helpers ---

    /** 8 characters from an unambiguous alphabet (no 0/O, 1/I/L); the bot stops listening to a sender after a few misses. */
    private String bindCode() {
        String alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown " + type.getSimpleName() + ": " + value);
        }
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    private static String cleanName(String name, String fallback) {
        String clean = name == null ? "" : name.strip();
        return clean.isEmpty() ? fallback : clean;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** The category a save asks for; blank means it didn't say, so the connector keeps {@code fallback}. */
    private static ConnectorCategory categoryOr(String raw, ConnectorCategory fallback) {
        return raw == null || raw.isBlank() ? fallback : ConnectorCategory.of(raw);
    }
}
