package com.superagent.knowledge;

import com.superagent.api.knowledge.AuthorizeKnowledgeBaseRequest;
import com.superagent.api.knowledge.KnowledgeAdapterDto;
import com.superagent.api.knowledge.CreateKnowledgeBaseRequest;
import com.superagent.api.knowledge.KnowledgeAuthDto;
import com.superagent.api.knowledge.KnowledgeBaseDto;
import com.superagent.api.knowledge.KnowledgeOAuthSettings;
import com.superagent.api.knowledge.KnowledgeSelectionDto;
import com.superagent.api.knowledge.UpdateKnowledgeBaseRequest;
import com.superagent.core.error.ConflictException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.knowledge.KnowledgeAdapter;
import com.superagent.core.knowledge.KnowledgeAuthMode;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseAuth;
import com.superagent.core.knowledge.KnowledgeBaseKind;
import com.superagent.core.knowledge.KnowledgeBaseStore;
import com.superagent.core.knowledge.KnowledgeSelection;
import com.superagent.core.security.SecretCipher;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** The company's knowledge bases: the built-in one always exists, external ones are added by an administrator. */
@Service
public class KnowledgeBaseService {

    private final KnowledgeBaseStore store;
    private final KnowledgeMcpTester tester;
    private final KnowledgeCredentialService credentials;
    private final SecretCipher cipher;
    private final KnowledgeAdapters adapters;
    private com.superagent.core.knowledge.KnowledgeChunkStore chunks; // optional: only the built-in index reports this

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setChunks(com.superagent.core.knowledge.KnowledgeChunkStore chunks) {
        this.chunks = chunks;
    }

    /** Whether the built-in text search uses its 2-gram index; the administration page says so when it can't. */
    public boolean textIndexed() {
        return chunks != null && chunks.indexedTextSearch();
    }

    /** Chunks of the built-in index and how many of them have a vector of {@code model} (null: none configured). */
    public com.superagent.core.knowledge.KnowledgeChunkStore.VectorCoverage vectorCoverage(String model) {
        return chunks == null ? new com.superagent.core.knowledge.KnowledgeChunkStore.VectorCoverage(0, 0)
                : chunks.coverage(model);
    }

    public KnowledgeBaseService(KnowledgeBaseStore store, KnowledgeMcpTester tester,
                                KnowledgeCredentialService credentials, SecretCipher cipher, KnowledgeAdapters adapters) {
        this.store = store;
        this.tester = tester;
        this.credentials = credentials;
        this.cipher = cipher;
        this.adapters = adapters;
        this.access = new KnowledgeBasePermissions();
    }

    // Who may view and manage which knowledge base: the company's permissions, on top of the role checks.
    private KnowledgeBasePermissions access;

    // The MCP-list servers a connector-backed base may search through (absent in unit tests without connectors).
    private KnowledgeMcpConnectors mcpConnectors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMcpConnectors(KnowledgeMcpConnectors mcpConnectors) {
        this.mcpConnectors = mcpConnectors;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAccess(KnowledgeBasePermissions access) {
        this.access = access;
    }

    private void requirePermitted(String user, String baseId, String action) {
        if (!access.permits(user, baseId, action)) {
            throw new com.superagent.core.error.ForbiddenException(
                    KnowledgeBasePermissions.MANAGE.equals(action)
                            ? "公司的权限设置不允许你管理这个知识库" : "公司的权限设置不允许你使用这个知识库");
        }
    }

    /** The code adapters installed, for the "add knowledge base" form. */
    public List<KnowledgeAdapterDto> adapters() {
        return adapters.all().stream().map(a -> new KnowledgeAdapterDto(a.type(), a.label(),
                a.access().name().toLowerCase(Locale.ROOT), a.needsEndpoint())).toList();
    }

    public List<KnowledgeBaseDto> list() {
        ensureBuiltin();
        return store.list().stream().map(KnowledgeBaseService::dto).toList();
    }

    /** What a non-admin may see: names to filter by, not endpoints or upstream errors — as far as permissions allow. */
    public List<com.superagent.api.knowledge.KnowledgeBaseSummaryDto> available(String user) {
        ensureBuiltin();
        return store.list().stream()
                .filter(b -> access.permits(user, b.id(), KnowledgeBasePermissions.VIEW))
                .map(b -> new com.superagent.api.knowledge.KnowledgeBaseSummaryDto(b.id(), b.name(),
                        b.kind().name().toLowerCase(Locale.ROOT), b.enabled(),
                        b.authMode().name().toLowerCase(Locale.ROOT), b.kind() == KnowledgeBaseKind.BUILTIN,
                        KnowledgeMcpConnectors.idOf(b.config())))
                .toList();
    }

    /** Every external base this person may need to authorise, with their current status. */
    public List<KnowledgeAuthDto> auths(String owner) {
        ensureBuiltin();
        Map<String, KnowledgeBaseAuth> stored = store.auths(owner).stream()
                .collect(Collectors.toMap(KnowledgeBaseAuth::baseId, a -> a, (a, b) -> b));
        return store.list().stream()
                .filter(b -> b.kind() != KnowledgeBaseKind.BUILTIN && b.authMode() != KnowledgeAuthMode.NONE)
                .filter(b -> access.permits(owner, b.id(), KnowledgeBasePermissions.VIEW))
                .map(b -> {
                    KnowledgeBaseAuth auth = stored.get(b.id());
                    return new KnowledgeAuthDto(b.id(), credentials.status(b, owner),
                            auth == null ? null : auth.authorizedAt(), auth == null ? null : auth.expiresAt());
                })
                .toList();
    }

    public KnowledgeBase require(String id) {
        ensureBuiltin();
        return store.find(id).orElseThrow(() -> new NotFoundException("知识库不存在：" + id));
    }

    /** Tests the connection (MCP) as this person and stores the health; the built-in one is always healthy. */
    public KnowledgeBaseDto test(String id, String owner) {
        KnowledgeBase base = require(id);
        requirePermitted(owner, base.id(), KnowledgeBasePermissions.VIEW);
        return dto(tester.test(base, owner));
    }

    /** Stores this person's own key for a base that asks for authorisation; the key is never returned. */
    public KnowledgeAuthDto authorize(String id, String owner, AuthorizeKnowledgeBaseRequest request) {
        KnowledgeBase base = require(id);
        requirePermitted(owner, base.id(), KnowledgeBasePermissions.VIEW);
        if (base.kind() == KnowledgeBaseKind.BUILTIN) {
            throw new ConflictException("内置知识库不需要授权");
        }
        if (base.authMode() == KnowledgeAuthMode.NONE) {
            throw new ConflictException("这个知识库是公开的，不需要授权");
        }
        if (base.authMode() == KnowledgeAuthMode.OAUTH) {
            throw new ConflictException("这个知识库用 OAuth 登录授权，不填 Key");
        }
        if (base.authMode() == KnowledgeAuthMode.CONNECTOR) {
            throw new ConflictException(KnowledgeMcpConnectors.idOf(base.config()) != null
                    ? "这个知识库用你在「MCP 列表」页的授权，请到那里授权"
                    : "这个知识库用你在「连接」页的授权，请到那里授权");
        }
        if (request == null || request.token() == null || request.token().isBlank()) {
            throw new IllegalArgumentException("需要填写这个知识库的 Key");
        }
        KnowledgeBaseAuth auth = credentials.authorize(base, owner, request.token(), request.expiresAt());
        return new KnowledgeAuthDto(auth.baseId(), auth.status(), auth.authorizedAt(), auth.expiresAt());
    }

    /** Takes this person's authorisation away; searches report the base as needing authorisation again. */
    public void revoke(String id, String owner) {
        KnowledgeBase base = require(id);
        requirePermitted(owner, base.id(), KnowledgeBasePermissions.VIEW);
        if (base.kind() == KnowledgeBaseKind.BUILTIN || base.authMode() == KnowledgeAuthMode.NONE) {
            throw new ConflictException("这个知识库不需要授权");
        }
        if (base.authMode() == KnowledgeAuthMode.CONNECTOR) {
            throw new ConflictException(KnowledgeMcpConnectors.idOf(base.config()) != null
                    ? "这个知识库用你在「MCP 列表」页的授权，请到那里撤销"
                    : "这个知识库用你在「连接」页的授权，请到那里撤销");
        }
        credentials.revoke(base, owner);
    }

    public KnowledgeBaseDto create(CreateKnowledgeBaseRequest request) {
        return create(request, null);
    }

    public KnowledgeBaseDto create(CreateKnowledgeBaseRequest request, String user) {
        requirePermitted(user, KnowledgeBasePermissions.LAYER, KnowledgeBasePermissions.MANAGE);
        KnowledgeBaseKind kind = kind(request.kind());
        if (kind == KnowledgeBaseKind.BUILTIN) {
            throw new ConflictException("内置知识库每家公司只有一个，不用新建");
        }
        Instant now = Instant.now();
        String name = name(request.name());
        KnowledgeAdapter adapter = kind == KnowledgeBaseKind.ADAPTER ? adapter(request.adapter()) : null;
        String connector = null;
        if (kind == KnowledgeBaseKind.MCP && blankToNull(request.connectorId()) != null) {
            connector = request.connectorId().strip();
            requireConnector(connector);
        }
        String endpoint = connector != null ? null : endpoint(kind, adapter, request.endpoint());
        KnowledgeAuthMode mode = connector != null ? KnowledgeAuthMode.CONNECTOR : mode(adapter, auth(request.authMode()));
        String config = config(request.config(), null, request.oauth(), mode, connector);
        if (adapter != null) {
            config = KnowledgeAdapters.withType(config, adapter.type());
        }
        KnowledgeBase base = new KnowledgeBase(UUID.randomUUID().toString(), name, kind, endpoint, config, true, mode,
                "unknown", null, null, now, now);
        return dto(store.save(base));
    }

    public KnowledgeBaseDto update(String id, UpdateKnowledgeBaseRequest request) {
        return update(id, request, null);
    }

    public KnowledgeBaseDto update(String id, UpdateKnowledgeBaseRequest request, String user) {
        KnowledgeBase base = require(id);
        requirePermitted(user, base.id(), KnowledgeBasePermissions.MANAGE);
        Instant now = Instant.now();
        String adapterType = base.kind() == KnowledgeBaseKind.ADAPTER ? KnowledgeAdapters.typeOf(base.config()) : null;
        KnowledgeAdapter adapter = adapterType == null ? null : adapters.find(adapterType).orElse(null);
        String oldConnector = KnowledgeMcpConnectors.idOf(base.config());
        String connector = base.kind() != KnowledgeBaseKind.MCP ? null
                : request.connectorId() == null ? oldConnector : blankToNull(request.connectorId());
        if (connector != null) {
            requireConnector(connector);
        }
        KnowledgeAuthMode mode = connector != null ? KnowledgeAuthMode.CONNECTOR
                : request.authMode() == null ? base.authMode() : mode(adapter, auth(request.authMode()));
        String config = request.config() == null && request.oauth() == null && mode == base.authMode()
                && Objects.equals(connector, oldConnector) ? base.config()
                : config(request.config() == null ? base.config() : request.config(), base.config(), request.oauth(), mode,
                        connector);
        if (adapterType != null) {
            config = KnowledgeAdapters.withType(config, adapterType); // a base keeps its adapter; add another instead
        }
        KnowledgeBase next = new KnowledgeBase(base.id(),
                request.name() == null || request.name().isBlank() ? base.name() : request.name().strip(),
                base.kind(),
                connector != null ? null
                        : request.endpoint() == null ? base.endpoint() : endpoint(base.kind(), adapter, request.endpoint()),
                config,
                request.enabled() == null ? base.enabled() : request.enabled(),
                mode,
                base.health(), base.lastError(), base.lastOkAt(), base.createdAt(), now);
        KnowledgeOAuthApp before = KnowledgeOAuthApp.of(base.config());
        KnowledgeOAuthApp after = KnowledgeOAuthApp.of(next.config());
        if (!Objects.equals(base.endpoint(), next.endpoint()) || base.authMode() != next.authMode()
                || (before != null && !before.sameAppAs(after))) {
            // Each person's key or token was given for the old address / way in / app; it must not follow the base.
            store.deleteAuths(base.id());
        }
        return dto(store.save(next));
    }

    public KnowledgeSelectionDto selection(String scopeType, String scopeId) {
        return selection(scopeType, scopeId, null);
    }

    /** The bases the scope is narrowed to, as far as {@code user} may view them. */
    public KnowledgeSelectionDto selection(String scopeType, String scopeId, String user) {
        String scope = KnowledgeSelection.scope(scopeType);
        List<String> ids = store.selection(scope, scopeId).stream()
                .filter(id -> access.permits(user, id, KnowledgeBasePermissions.VIEW)).toList();
        return new KnowledgeSelectionDto(scope, scopeId, ids);
    }

    /**
     * Narrows an Agent / project to a set of bases; an empty set means every enabled base again. The caller must
     * already have checked that the person owns the Agent / project.
     */
    public KnowledgeSelectionDto select(String scopeType, String scopeId, List<String> baseIds) {
        return select(scopeType, scopeId, baseIds, null);
    }

    public KnowledgeSelectionDto select(String scopeType, String scopeId, List<String> baseIds, String user) {
        String scope = KnowledgeSelection.scope(scopeType);
        if (scopeId == null || scopeId.isBlank()) {
            throw new IllegalArgumentException("需要指定 Agent 或项目");
        }
        List<String> ids = baseIds == null ? List.of()
                : baseIds.stream().filter(s -> s != null && !s.isBlank()).map(String::strip).distinct().toList();
        for (String id : ids) {
            require(id);
            if (!access.permits(user, id, KnowledgeBasePermissions.VIEW)) {
                throw new com.superagent.core.error.ForbiddenException("公司的权限设置不允许你使用这个知识库：" + id);
            }
        }
        store.saveSelection(scope, scopeId, ids);
        return new KnowledgeSelectionDto(scope, scopeId, ids);
    }

    public void delete(String id) {
        delete(id, null);
    }

    public void delete(String id, String user) {
        requirePermitted(user, id, KnowledgeBasePermissions.MANAGE);
        if (KnowledgeBase.BUILTIN_ID.equals(id)) {
            throw new ConflictException("内置知识库不能删除");
        }
        KnowledgeBase base = require(id);
        if (base.kind() == KnowledgeBaseKind.BUILTIN) {
            throw new ConflictException("内置知识库不能删除");
        }
        store.deleteAuths(base.id());
        store.delete(base.id());
    }

    private void ensureBuiltin() {
        if (store.find(KnowledgeBase.BUILTIN_ID).isEmpty()) {
            store.save(KnowledgeBase.builtin(Instant.now()));
        }
    }

    private static KnowledgeBaseDto dto(KnowledgeBase b) {
        KnowledgeOAuthApp app = KnowledgeOAuthApp.of(b.config());
        KnowledgeOAuthSettings oauth = app == null ? null : new KnowledgeOAuthSettings(app.authorizeUrl(),
                app.tokenUrl(), app.clientId(), null, app.scopes(), app.clientSecretCipher() != null);
        return new KnowledgeBaseDto(b.id(), b.name(), b.kind().name().toLowerCase(Locale.ROOT), b.endpoint(),
                b.enabled(), b.authMode().name().toLowerCase(Locale.ROOT), b.health(), b.lastError(), b.lastOkAt(),
                b.kind() == KnowledgeBaseKind.BUILTIN, oauth, KnowledgeAdapters.typeOf(b.config()),
                KnowledgeMcpConnectors.idOf(b.config()));
    }

    private void requireConnector(String connectorId) {
        if (mcpConnectors == null || !mcpConnectors.allowed(connectorId)) {
            throw new IllegalArgumentException("请选择一个支持个人授权的 MCP 服务");
        }
    }

    /**
     * The stored configuration: the administrator's own settings, plus the OAuth app ({@code oauth} on its own key,
     * never taken from the free-form JSON). A blank secret keeps the saved one; an OAuth base must have a usable app.
     */
    private String config(String raw, String previous, KnowledgeOAuthSettings oauth, KnowledgeAuthMode mode,
                          String connectorId) {
        KnowledgeOAuthApp old = KnowledgeOAuthApp.of(previous);
        KnowledgeOAuthApp app = old;
        if (oauth != null) {
            String secret = blankToNull(oauth.clientSecret());
            app = new KnowledgeOAuthApp(oauthUrl(oauth.authorizeUrl(), false), oauthUrl(oauth.tokenUrl(), true),
                    blankToNull(oauth.clientId()),
                    secret != null ? cipher.encrypt(secret) : old == null ? null : old.clientSecretCipher(),
                    blankToNull(oauth.scopes()));
        }
        if (mode != KnowledgeAuthMode.OAUTH) {
            app = null;
        } else if (app == null || !app.usable()) {
            throw new IllegalArgumentException("OAuth 知识库需要填写授权地址、Token 地址和 Client ID");
        }
        String own = KnowledgeOAuthApp.into(blankToNull(raw), null); // an "oauth" typed into the JSON is ignored
        return KnowledgeMcpConnectors.withId(KnowledgeOAuthApp.into(own, app), connectorId);
    }

    /** https only; the token URL is called by this server, so it must also be a public address. */
    private static String oauthUrl(String raw, boolean calledByServer) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        if (!value.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("OAuth 地址必须是 https://");
        }
        if (calledByServer) {
            try {
                com.superagent.core.net.EgressGuard.PUBLIC_ONLY.check(value);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Token 地址不可用：" + e.getMessage());
            }
        }
        return value;
    }

    private static KnowledgeBaseKind kind(String raw) {
        if (raw == null || raw.isBlank()) {
            return KnowledgeBaseKind.MCP;
        }
        try {
            return KnowledgeBaseKind.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的知识库类型：" + raw);
        }
    }

    private static KnowledgeAuthMode auth(String raw) {
        if (raw == null || raw.isBlank()) {
            return KnowledgeAuthMode.PER_USER_KEY;
        }
        try {
            return KnowledgeAuthMode.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的授权方式：" + raw);
        }
    }

    /**
     * A fetch target must be https and public: the guard resolves every address and refuses loopback, private,
     * link-local and metadata. An adapter that queries a fixed platform (Feishu) takes no address. Connectors also
     * refuse redirects when they fetch.
     */
    private static String endpoint(KnowledgeBaseKind kind, KnowledgeAdapter adapter, String raw) {
        String value = blankToNull(raw);
        boolean needed = kind == KnowledgeBaseKind.MCP || (adapter != null && adapter.needsEndpoint());
        if (!needed) {
            return null;
        }
        if (value == null) {
            throw new IllegalArgumentException(kind == KnowledgeBaseKind.MCP ? "MCP 知识库需要填写地址" : "这个适配器需要填写服务地址");
        }
        if (!value.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("知识库地址必须是 https://");
        }
        try {
            com.superagent.core.net.EgressGuard.PUBLIC_ONLY.check(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("知识库地址不可用：" + e.getMessage());
        }
        return value;
    }

    private KnowledgeAdapter adapter(String type) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("请选择适配器");
        }
        return adapters.find(type.strip()).orElseThrow(() -> new IllegalArgumentException("没有这个适配器：" + type));
    }

    /** An adapter over a connector always uses the person's connector authorisation; nothing else may claim that. */
    private static KnowledgeAuthMode mode(KnowledgeAdapter adapter, KnowledgeAuthMode asked) {
        if (adapter != null && adapter.access() == KnowledgeAdapter.Access.CONNECTOR) {
            return KnowledgeAuthMode.CONNECTOR;
        }
        if (asked == KnowledgeAuthMode.CONNECTOR) {
            throw new IllegalArgumentException("只有连接器类的适配器或用「MCP 列表」服务的知识库用个人授权");
        }
        return asked;
    }

    private static String name(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("知识库需要一个名称");
        }
        return raw.strip();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
