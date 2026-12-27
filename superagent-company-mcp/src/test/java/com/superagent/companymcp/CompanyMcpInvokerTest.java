package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.superagent.core.companymcp.CompanyMcpCall;
import com.superagent.core.companymcp.CompanyMcpCallStore;
import com.superagent.core.companymcp.CompanyMcpConfirmation;
import com.superagent.core.companymcp.CompanyMcpConfirmationStore;
import com.superagent.core.companymcp.CompanyMcpCredential;
import com.superagent.core.companymcp.CompanyMcpCredentialStore;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpOperationStore;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.companymcp.CompanyMcpSystemStore;
import com.superagent.core.permission.PermissionProviderConfig;
import com.superagent.core.permission.PermissionProviderStore;
import com.superagent.core.permission.PermissionRule;
import com.superagent.core.permission.PermissionRuleStore;
import com.superagent.core.permission.Subject;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.TenantContext;
import com.superagent.permission.PermissionService;
import com.superagent.permission.ResourceTypeRegistry;
import com.superagent.permission.SubjectResolver;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The invoker builds the request from the configuration only, checks permissions, guards the network and logs calls. */
class CompanyMcpInvokerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private static final class Systems implements CompanyMcpSystemStore {
        final Map<String, CompanyMcpSystem> rows = new LinkedHashMap<>();
        @Override public List<CompanyMcpSystem> list() { return List.copyOf(rows.values()); }
        @Override public Optional<CompanyMcpSystem> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public CompanyMcpSystem save(CompanyMcpSystem s) { rows.put(s.id(), s); return s; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    private static final class Operations implements CompanyMcpOperationStore {
        final Map<String, CompanyMcpOperation> rows = new LinkedHashMap<>();
        @Override public List<CompanyMcpOperation> list() { return List.copyOf(rows.values()); }
        @Override public List<CompanyMcpOperation> ofSystem(String systemId) {
            return rows.values().stream().filter(o -> o.systemId().equals(systemId)).toList();
        }
        @Override public Optional<CompanyMcpOperation> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<CompanyMcpOperation> findByKey(String key) {
            return rows.values().stream().filter(o -> o.key().equals(key)).findFirst();
        }
        @Override public CompanyMcpOperation save(CompanyMcpOperation o) { rows.put(o.id(), o); return o; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    private static final class Calls implements CompanyMcpCallStore {
        final List<CompanyMcpCall> rows = new CopyOnWriteArrayList<>();
        @Override public void append(CompanyMcpCall c) { rows.add(c); }
        @Override public List<CompanyMcpCall> list(String systemId, String tool, String userId, String status, int limit) {
            return rows.stream().limit(limit).toList();
        }
    }

    private static final class Confirmations implements CompanyMcpConfirmationStore {
        final Map<String, CompanyMcpConfirmation> rows = new java.util.concurrent.ConcurrentHashMap<>();

        @Override public void save(CompanyMcpConfirmation c) { rows.put(c.id(), c); }
        @Override public Optional<CompanyMcpConfirmation> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<CompanyMcpConfirmation> findLatest(String scopeKey, String operationId, String argsHash,
                                                                    String requester) {
            return rows.values().stream()
                    .filter(c -> c.scopeKey().equals(scopeKey) && c.operationId().equals(operationId)
                            && c.argsHash().equals(argsHash) && c.requester().equals(requester))
                    .max(java.util.Comparator.comparing(CompanyMcpConfirmation::createdAt));
        }
        @Override public List<CompanyMcpConfirmation> pending(String requester, String agentId, String taskId,
                                                              Instant now, int limit) {
            return rows.values().stream()
                    .filter(c -> c.requester().equals(requester) && c.status() == CompanyMcpConfirmation.Status.PENDING
                            && !c.expired(now))
                    .filter(c -> (agentId == null || agentId.equals(c.agentId()))
                            && (taskId == null || taskId.equals(c.taskId())))
                    .sorted(java.util.Comparator.comparing(CompanyMcpConfirmation::createdAt))
                    .limit(limit).toList();
        }
        @Override public synchronized boolean decide(String id, CompanyMcpConfirmation.Status status,
                                                    String decidedBy, Instant decidedAt, Instant expiresAt) {
            CompanyMcpConfirmation c = rows.get(id);
            if (c == null || c.status() != CompanyMcpConfirmation.Status.PENDING) return false;
            rows.put(id, c.withStatus(status, decidedBy, decidedAt, expiresAt));
            return true;
        }
    }

    private static final class Credentials implements CompanyMcpCredentialStore {
        final Map<String, CompanyMcpCredential> rows = new java.util.concurrent.ConcurrentHashMap<>();
        private static String k(String systemId, String owner) { return systemId + "|" + owner; }
        @Override public Optional<CompanyMcpCredential> find(String systemId, String owner) {
            return Optional.ofNullable(rows.get(k(systemId, owner)));
        }
        @Override public List<CompanyMcpCredential> list(String systemId) {
            return rows.values().stream().filter(c -> c.systemId().equals(systemId)).toList();
        }
        @Override public void save(CompanyMcpCredential c) { rows.put(k(c.systemId(), c.owner()), c); }
        @Override public void delete(String systemId, String owner) { rows.remove(k(systemId, owner)); }
        @Override public void deleteAll(String systemId) { rows.values().removeIf(c -> c.systemId().equals(systemId)); }
        @Override public void deleteByOwner(String owner) { rows.values().removeIf(c -> c.owner().equals(owner)); }
    }

    private final Systems systems = new Systems();
    private final Operations operations = new Operations();
    private final Calls calls = new Calls();
    private final Confirmations confirmationsStore = new Confirmations();
    private final Credentials personalCredentials = new Credentials();
    private CompanyMcpConfirmations confirmations;
    private final Map<String, PermissionRule> rules = new LinkedHashMap<>();
    private HttpServer server;
    private PermissionService permissions;
    private CompanyMcpInvoker invoker;
    private SecretCipher cipher;
    private String baseUrl;
    private final List<String> seenAuth = new CopyOnWriteArrayList<>();
    private final List<String> seenPaths = new CopyOnWriteArrayList<>();
    private final List<String> seenUsers = new CopyOnWriteArrayList<>();
    private final List<String> seenSigs = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> reply = new AtomicReference<>("{\"ok\":true}");
    private final java.util.concurrent.atomic.AtomicInteger status = new java.util.concurrent.atomic.AtomicInteger(200);

    @BeforeEach
    void setUp() throws Exception {
        TenantContext.set("acme");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tickets", exchange -> {
            seenAuth.add(exchange.getRequestHeaders().getFirst("Authorization"));
            seenUsers.add(exchange.getRequestHeaders().getFirst("X-SuperAgent-User"));
            seenSigs.add(exchange.getRequestHeaders().getFirst("X-SuperAgent-Signature"));
            seenPaths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getRequestBody().readAllBytes();
            byte[] out = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), "HEAD".equals(exchange.getRequestMethod()) ? -1 : out.length);
            if (!"HEAD".equals(exchange.getRequestMethod())) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api";
        ResourceTypeRegistry types = new ResourceTypeRegistry();
        types.register(new CompanyMcpPermissions().companyMcpToolResourceType());
        permissions = new PermissionService(types, new PermissionRuleStore() {
            @Override public List<PermissionRule> list() { return List.copyOf(rules.values()); }
            @Override public Optional<PermissionRule> find(String id) { return Optional.ofNullable(rules.get(id)); }
            @Override public PermissionRule save(PermissionRule r) { rules.put(r.id(), r); return r; }
            @Override public void delete(String id) { rules.remove(id); }
        }, new PermissionProviderStore() {
            @Override public Optional<PermissionProviderConfig> find() { return Optional.empty(); }
            @Override public PermissionProviderConfig save(PermissionProviderConfig c) { return c; }
        });
        SubjectResolver subjects = mock(SubjectResolver.class);
        when(subjects.resolve("u1", "a1")).thenReturn(new Subject("u1", Set.of("USER"), Set.of("d1")));
        when(subjects.resolve("u1", null)).thenReturn(new Subject("u1", Set.of("USER"), Set.of("d1")));
        when(subjects.resolve("u2", "a1")).thenReturn(new Subject("u2", Set.of("USER"), Set.of("d1")));
        confirmations = new CompanyMcpConfirmations(confirmationsStore, systems, operations);
        confirmations.setTimings(2, 60, 10);
        invoker = new CompanyMcpInvoker(systems, operations, calls, permissions, subjects, confirmations);
        cipher = mock(SecretCipher.class);
        when(cipher.decrypt("c:tok")).thenReturn("s3cret");
        when(cipher.decrypt("c:hmac")).thenReturn("k1");
        when(cipher.decrypt("c:mine")).thenReturn("my-token");
        invoker.setCipher(cipher);
        invoker.setCredentials(personalCredentials);

        systems.save(new CompanyMcpSystem("s1", "工单", null, null, baseUrl, CompanyMcpSystem.AUTH_BEARER, "c:tok",
                "{\"allowPrivate\":true,\"maxResultBytes\":1000,\"hostWhitelist\":[\"127.0.0.1\"]}", true,
                "root", "root", NOW, NOW));
        operations.save(op("o1", "ticket_get", "GET", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"},\"q\":{\"type\":\"string\"}},"
                        + "\"required\":[\"id\"],\"x-locations\":{\"q\":\"query\"}}", "read", true));
        operations.save(op("o2", "ticket_update", "POST", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"},\"title\":{\"type\":\"string\"}},"
                        + "\"required\":[\"id\"]}", "write", true));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        TenantContext.clear();
    }

    private static CompanyMcpOperation op(String id, String key, String method, String path, String schema,
                                          String risk, boolean enabled) {
        return new CompanyMcpOperation(id, "s1", key, key, "说明 " + key, method, path, schema, null, risk, enabled,
                "root", "root", NOW, NOW);
    }

    private static McpGrants.Grant grant() {
        return grantFor("u1");
    }

    private static McpGrants.Grant grantFor(String user) {
        return new McpGrants.Grant("tok-" + Math.random(), McpGrants.Kind.CHAT, user, null, "a1", null, null, null);
    }

    private void systemLimits(String limits) {
        systems.save(new CompanyMcpSystem("s1", "工单", null, null, baseUrl, CompanyMcpSystem.AUTH_BEARER, "c:tok",
                "{\"allowPrivate\":true,\"maxResultBytes\":1000,\"hostWhitelist\":[\"127.0.0.1\"],"
                        + "\"rateLimit\":" + limits + "}", true, "root", "root", NOW, NOW));
    }

    @Test
    void resourcesListNamesTheResourcesAndTheirTools() {
        McpGrants.Grant g = grant();
        var result = invoker.call(g, "resources_list", JSON.createObjectNode());
        assertThat(result.text()).contains("工单（HTTP）").contains("ticket_get");
        assertThat(invoker.toolsFor(g)).filteredOn(t -> t.path("name").asText().equals("ticket_get")).singleElement()
                .satisfies(t -> assertThat(t.path("description").asText()).startsWith("HTTP 资源「工单」："));
        assertThat(invoker.allTools()).extracting(t -> t.path("name").asText()).contains("ticket_get", "resources_list");
    }

    @Test
    void theRunSeesOnlyToolsItsInitiatorMayInvokeAndCallsAreBuiltFromTheConfiguration() throws Exception {
        McpGrants.Grant g = grant();
        assertThat(invoker.toolsFor(g)).extracting(t -> t.path("name").asText())
                .containsExactly("ticket_get", "resources_list");
        ObjectNode def = invoker.toolsFor(g).get(0);
        assertThat(def.path("inputSchema").path("properties").has("x-locations")).isFalse();
        assertThat(def.path("inputSchema").path("required").get(0).asText()).isEqualTo("id");

        reply.set("{\"ticket\":{\"id\":\"A 1\"}}");
        var result = invoker.call(g, "ticket_get", JSON.readTree("{\"id\":\"A 1\",\"q\":\"hello\"}"));
        assertThat(result.text()).isEqualTo("{\"ticket\":{\"id\":\"A 1\"}}");
        assertThat(seenPaths).containsExactly("GET /api/tickets/A%201?q=hello");
        assertThat(seenAuth).containsExactly("Bearer s3cret");
        assertThat(calls.rows).singleElement().satisfies(c -> {
            assertThat(c.allowed()).isTrue();
            assertThat(c.status()).isEqualTo(CompanyMcpCall.STATUS_OK);
            assertThat(c.tool()).isEqualTo("ticket_get");
            assertThat(c.userId()).isEqualTo("u1");
            assertThat(c.runKind()).isEqualTo("chat");
            assertThat(c.paramsDigest()).contains("id=\"A 1\"", "q=\"hello\"");
        });

        // Large results are capped.
        reply.set("{\"data\":\"" + "x".repeat(3000) + "\"}");
        assertThat(invoker.call(g, "ticket_get", JSON.readTree("{\"id\":\"1\"}")).text())
                .endsWith("…（结果过长，已截断）").hasSizeLessThan(1200);

        // A write tool without a rule is neither offered nor callable; an allow rule opens it.
        assertThatThrownBy(() -> invoker.call(g, "ticket_update", JSON.readTree("{\"id\":\"1\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("没有权限");
        assertThat(calls.rows.get(calls.rows.size() - 1).status()).isEqualTo(CompanyMcpCall.STATUS_DENIED);

        rules.put("r1", new PermissionRule("r1", "acme", CompanyMcpPermissions.TYPE, CompanyMcpPermissions.INVOKE,
                "ticket_update", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.ALLOW, "root", NOW, NOW));
        permissions.invalidate("acme");
        // A write call waits for its initiator's confirmation; once confirmed the request is sent.
        reply.set("{\"ok\":true}");
        var write = callConfirmed(g, "ticket_update", JSON.readTree("{\"id\":\"2\",\"title\":\"新标题\"}"), "u1");
        assertThat(write.text()).isEqualTo("{\"ok\":true}");
        assertThat(seenPaths.get(seenPaths.size() - 1)).isEqualTo("POST /api/tickets/2");
        assertThat(calls.rows.get(calls.rows.size() - 1).confirmedBy()).isEqualTo("u1");
    }

    /** Calls the tool on another thread and confirms the pending card as {@code user}. */
    private McpToolResult callConfirmed(McpGrants.Grant g, String name, JsonNode args, String user) throws Exception {
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var f = pool.submit(() -> TenantContext.call("acme", () -> invoker.call(g, name, args)));
            String id = awaitPending();
            confirmations.confirm(id, user);
            return f.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private String awaitPending() throws Exception {
        long until = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < until) {
            var p = confirmationsStore.rows.values().stream()
                    .filter(c -> c.status() == CompanyMcpConfirmation.Status.PENDING).findFirst();
            if (p.isPresent()) {
                return p.get().id();
            }
            Thread.sleep(10);
        }
        throw new AssertionError("no pending confirmation");
    }

    @Test
    void writeCallsWaitForTheirInitiatorAndCancelledOrTimedOutCallsAreNeverSent() throws Exception {
        rules.put("r1", new PermissionRule("r1", "acme", CompanyMcpPermissions.TYPE, CompanyMcpPermissions.INVOKE,
                "ticket_update", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.ALLOW, "root", NOW, NOW));
        permissions.invalidate("acme");
        McpGrants.Grant g = grant();

        // Cancelled: refused, and nothing goes out.
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            JsonNode args5 = JSON.readTree("{\"id\":\"5\"}");
            var f = pool.submit(() -> TenantContext.call("acme", () -> invoker.call(g, "ticket_update", args5)));
            String id = awaitPending();
            confirmations.cancel(id, "u1");
            assertThatThrownBy(() -> f.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(McpToolException.class).hasRootCauseMessage("发起人取消了这次调用，未发出请求");
        } finally {
            pool.shutdownNow();
        }
        assertThat(seenPaths).isEmpty();

        // Same turn, same arguments, after a confirmed call: no second card is raised.
        McpGrants.Grant turn = new McpGrants.Grant("tok-turn", McpGrants.Kind.CHAT, "u1", null, "a1", "s1", "m1", null);
        callConfirmed(turn, "ticket_update", JSON.readTree("{\"id\":\"6\",\"title\":\"a\"}"), "u1");
        int cards = confirmationsStore.rows.size();
        invoker.call(turn, "ticket_update", JSON.readTree("{\"title\":\"a\",\"id\":\"6\"}"));
        assertThat(confirmationsStore.rows).hasSize(cards);
        assertThat(seenPaths).hasSize(2);

        // Changed arguments need a new confirmation (times out when nobody answers).
        confirmations.setTimings(0, 60, 5);
        assertThatThrownBy(() -> invoker.call(turn, "ticket_update", JSON.readTree("{\"id\":\"7\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("超时");
        assertThat(seenPaths).hasSize(2);
    }

    @Test
    void aTaskWriteMayBeConfirmedByTheUsersRuleButADestructiveCallNeverIs() throws Exception {
        rules.put("r1", new PermissionRule("r1", "acme", CompanyMcpPermissions.TYPE, CompanyMcpPermissions.INVOKE,
                "ticket_update", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.ALLOW, "root", NOW, NOW));
        permissions.invalidate("acme");
        operations.save(op("o4", "ticket_delete", "DELETE", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                "destructive", true));
        rules.put("r2", new PermissionRule("r2", "acme", CompanyMcpPermissions.TYPE, CompanyMcpPermissions.INVOKE,
                "ticket_delete", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.ALLOW, "root", NOW, NOW));
        permissions.invalidate("acme");
        var confirmedTypes = new java.util.concurrent.CopyOnWriteArrayList<com.superagent.core.proxyconfirm.ConfirmType>();
        confirmations.setProxyGate(new com.superagent.core.proxyconfirm.ProxyConfirmGate() {
            @Override public Decision decide(String owner, String projectId,
                                             com.superagent.core.proxyconfirm.ConfirmType type, String objectType,
                                             String objectId, Map<String, Object> facts) {
                confirmedTypes.add(type);
                return type == com.superagent.core.proxyconfirm.ConfirmType.COMPANY_MCP_WRITE
                        ? new Decision(true, "按你的规则代确认", "rec-1")
                        : new Decision(false, "只能本人确认", null);
            }
            @Override public Optional<com.superagent.core.proxyconfirm.ConfirmType> claimable(String owner,
                                                                                              String recordId, String objectId) {
                return Optional.empty();
            }
            @Override public void attach(String owner, String recordId, String objectId) { }
        });
        McpGrants.Grant task = new McpGrants.Grant("tok-task", McpGrants.Kind.TASK, "u1", "t1", null, null, null, null);

        invoker.call(task, "ticket_update", JSON.readTree("{\"id\":\"8\",\"title\":\"b\"}"));
        assertThat(calls.rows.get(calls.rows.size() - 1).confirmedBy()).isEqualTo("superagent");
        assertThat(confirmedTypes).containsExactly(com.superagent.core.proxyconfirm.ConfirmType.COMPANY_MCP_WRITE);

        // Destructive: the rule is never asked; it waits for the person.
        confirmations.setTimings(0, 60, 5);
        assertThatThrownBy(() -> invoker.call(task, "ticket_delete", JSON.readTree("{\"id\":\"8\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("超时");
        assertThat(confirmedTypes).containsExactly(com.superagent.core.proxyconfirm.ConfirmType.COMPANY_MCP_WRITE);
    }

    @Test
    void debuggingAWriteToolNeedsAnExplicitConfirmEachTime() throws Exception {
        reply.set("{\"ok\":true}");
        assertThatThrownBy(() -> invoker.debug("o2", JSON.readTree("{\"id\":\"1\"}"), "root"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("确认执行");
        var ok = invoker.debug("o2", JSON.readTree("{\"id\":\"1\"}"), "root", true);
        assertThat(ok.ok()).isTrue();
        assertThat(calls.rows.get(calls.rows.size() - 1).confirmedBy()).isEqualTo("root");
    }

    @Test
    void identityPassthroughSignsTheInitiatorAndMissingArgumentsAreRefused() throws Exception {
        CompanyMcpSystem withPassthrough = new CompanyMcpSystem("s1", "工单", null, null, baseUrl,
                CompanyMcpSystem.AUTH_BEARER, "c:tok",
                "{\"allowPrivate\":true,\"identityPassthrough\":true,\"identitySecretCipher\":\"c:hmac\"}", true,
                "root", "root", NOW, NOW);
        systems.save(withPassthrough);
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"7\"}"));
        assertThat(seenUsers.get(seenUsers.size() - 1)).isEqualTo("u1");
        assertThat(seenSigs.get(seenSigs.size() - 1)).matches("[0-9a-f]{64}");

        assertThatThrownBy(() -> invoker.call(grant(), "ticket_get", JSON.readTree("{\"q\":\"x\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("缺少参数：id");
    }

    @Test
    void debugRunsTheSameExecutionPathRecordsADebugCallAndWorksForDrafts() throws Exception {
        reply.set("{\"ticket\":{\"id\":\"9\"}}");
        var result = invoker.debug("o1", JSON.readTree("{\"id\":\"9\"}"), "root");
        assertThat(result.ok()).isTrue();
        assertThat(result.httpStatus()).isEqualTo(200);
        assertThat(result.body()).contains("\"id\":\"9\"");
        assertThat(seenPaths.get(seenPaths.size() - 1)).isEqualTo("GET /api/tickets/9");
        assertThat(calls.rows).singleElement().satisfies(c -> {
            assertThat(c.runKind()).isEqualTo("debug");
            assertThat(c.userId()).isEqualTo("root");
            assertThat(c.tool()).isEqualTo("ticket_get");
            assertThat(c.status()).isEqualTo(CompanyMcpCall.STATUS_OK);
        });

        // A draft (disabled) tool can be tried from the debug panel; a missing argument is reported, not thrown.
        operations.save(op("o3", "ticket_draft", "GET", "/tickets", "{\"type\":\"object\",\"properties\":{}}",
                "read", false));
        assertThat(invoker.debug("o3", JSON.readTree("{}"), "root").ok()).isTrue();
        var missing = invoker.debug("o1", JSON.readTree("{}"), "root");
        assertThat(missing.ok()).isFalse();
        assertThat(missing.error()).contains("缺少参数：id");
    }

    @Test
    void personalTokenAuthUsesTheInitiatorsOwnTokenAndSharedAndPersonalUsesItOnlyForWrites() throws Exception {
        systems.save(new CompanyMcpSystem("s2", "个人系统", null, null, baseUrl, CompanyMcpSystem.AUTH_PERSONAL_TOKEN,
                null, "{\"allowPrivate\":true}", true, "root", "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o21", "s2", "mine_get", "mine_get", "说明", "GET", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                null, "read", true, "root", "root", NOW, NOW));
        McpGrants.Grant g = grant();

        // Without a personal token nothing goes out, and the message says where to connect.
        assertThatThrownBy(() -> invoker.call(g, "mine_get", JSON.readTree("{\"id\":\"1\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("连接器");
        assertThat(seenPaths).isEmpty();

        personalCredentials.save(new CompanyMcpCredential("s2", "u1", "c:mine", null, NOW));
        reply.set("{\"ok\":true}");
        invoker.call(g, "mine_get", JSON.readTree("{\"id\":\"1\"}"));
        assertThat(seenAuth.get(seenAuth.size() - 1)).isEqualTo("Bearer my-token");

        // shared_and_personal: the read still uses the company credential, the write needs the person's own token.
        systems.save(new CompanyMcpSystem("s3", "混合系统", null, null, baseUrl,
                CompanyMcpSystem.AUTH_SHARED_AND_PERSONAL, "c:tok", "{\"allowPrivate\":true}", true,
                "root", "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o31", "s3", "mix_get", "mix_get", "说明", "GET", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                null, "read", true, "root", "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o32", "s3", "mix_write", "mix_write", "说明", "POST", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                null, "write", true, "root", "root", NOW, NOW));
        invoker.call(g, "mix_get", JSON.readTree("{\"id\":\"1\"}"));
        assertThat(seenAuth.get(seenAuth.size() - 1)).isEqualTo("Bearer s3cret");

        rules.put("r3", new PermissionRule("r3", "acme", CompanyMcpPermissions.TYPE, CompanyMcpPermissions.INVOKE,
                "mix_write", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.ALLOW, "root", NOW, NOW));
        permissions.invalidate("acme");
        // No personal token for s3 yet: the confirmation card is answered, then the call still refuses to go out.
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            JsonNode args = JSON.readTree("{\"id\":\"1\"}");
            var f = pool.submit(() -> TenantContext.call("acme", () -> invoker.call(g, "mix_write", args)));
            String id = awaitPending();
            confirmations.confirm(id, "u1");
            assertThatThrownBy(() -> f.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(McpToolException.class).hasMessageContaining("连接器");
        } finally {
            pool.shutdownNow();
        }
        int before = seenAuth.size();
        personalCredentials.save(new CompanyMcpCredential("s3", "u1", "c:mine", null, NOW));
        var pool2 = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            JsonNode args = JSON.readTree("{\"id\":\"2\"}"); // other arguments: a fresh card
            var f = pool2.submit(() -> TenantContext.call("acme", () -> invoker.call(g, "mix_write", args)));
            String id = awaitPending();
            confirmations.confirm(id, "u1");
            f.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool2.shutdownNow();
        }
        assertThat(seenAuth.size()).isEqualTo(before + 1);
        assertThat(seenAuth.get(seenAuth.size() - 1)).isEqualTo("Bearer my-token");
        assertThat(seenPaths.get(seenPaths.size() - 1)).isEqualTo("POST /api/tickets/2");
    }

    @Test
    void oauthAuthUsesTheInitiatorsAccessTokenAndSendsThemToConnectorsWhenNotAuthorized() throws Exception {
        String config = "{\"allowPrivate\":true,\"oauth\":{\"authorizeUrl\":\"https://idp.example/authorize\","
                + "\"tokenUrl\":\"https://idp.example/token\",\"clientId\":\"app\"}}";
        systems.save(new CompanyMcpSystem("s6", "OAuth 系统", null, null, baseUrl, CompanyMcpSystem.AUTH_OAUTH, null,
                config, true, "root", "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o61", "s6", "oauth_get", "oauth_get", "说明", "GET", "/tickets/{id}",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}",
                null, "read", true, "root", "root", NOW, NOW));
        invoker.setOAuth(new CompanyMcpOAuthService(systems, personalCredentials, cipher));
        McpGrants.Grant g = grant();

        // Not signed in: nothing goes out, and the message says where to authorize.
        assertThatThrownBy(() -> invoker.call(g, "oauth_get", JSON.readTree("{\"id\":\"1\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("连接器");
        assertThat(seenPaths).isEmpty();

        when(cipher.decrypt("c:oauth")).thenReturn("oauth-token");
        personalCredentials.save(new CompanyMcpCredential("s6", "u1", "c:oauth", null, NOW, null, null));
        reply.set("{\"ok\":true}");
        invoker.call(g, "oauth_get", JSON.readTree("{\"id\":\"1\"}"));
        assertThat(seenAuth.get(seenAuth.size() - 1)).isEqualTo("Bearer oauth-token");
    }

    @Test
    void sqlSystemsRunParameterizedReadOnlyQueriesThroughTheSameCallPath() throws Exception {
        String url = "jdbc:h2:mem:cmcp" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var c = java.sql.DriverManager.getConnection(url + ";DB_CLOSE_DELAY=-1", null, null);
             var st = c.createStatement()) {
            st.execute("CREATE TABLE tickets (id INT, name VARCHAR(50))");
            st.execute("INSERT INTO tickets VALUES (1, 'a'), (2, 'b'), (3, 'a')");
        }
        systems.save(new CompanyMcpSystem("s7", "数据库", null, null, url, CompanyMcpSystem.AUTH_NONE, null,
                "{\"protocol\":\"sql\",\"allowPrivate\":true,\"database\":{\"maxRows\":10}}", true, "root",
                "root", NOW, NOW));
        operations.save(new CompanyMcpOperation("o71", "s7", "ticket_by_name", "ticket_by_name", "说明", "SQL",
                "SELECT id, name FROM tickets WHERE name = :name ORDER BY id",
                "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}",
                null, "read", true, "root", "root", NOW, NOW));
        var found = invoker.debug("o71", JSON.readTree("{\"name\":\"a\"}"), "root");
        assertThat(found.ok()).isTrue();
        assertThat(found.body()).containsIgnoringCase("\"id\":1").containsIgnoringCase("\"id\":3")
                .doesNotContainIgnoringCase("\"id\":2");
        var missing = invoker.debug("o71", JSON.readTree("{}"), "root");
        assertThat(missing.ok()).isFalse();
        assertThat(missing.error()).contains("缺少参数");
    }

    @Test
    void rateLimitsAreEnforcedPerEmployeePerToolAndPerSystem() throws Exception {
        reply.set("{\"ok\":true}");

        // Per employee: two calls a minute for u1; a third is refused before any request goes out, and is logged.
        systemLimits("{\"perUser\":2,\"perTool\":10,\"perCompany\":10,\"windowSeconds\":60}");
        invoker.setRateLimiter(new CompanyMcpRateLimiter());
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"1\"}"));
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"2\"}"));
        int sent = seenPaths.size();
        assertThatThrownBy(() -> invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"3\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("调用太频繁");
        assertThat(seenPaths).hasSize(sent);
        assertThat(calls.rows.get(calls.rows.size() - 1).status()).isEqualTo(CompanyMcpCall.STATUS_DENIED);
        assertThat(calls.rows.get(calls.rows.size() - 1).reason()).contains("调用太频繁");
        invoker.call(grantFor("u2"), "ticket_get", JSON.readTree("{\"id\":\"4\"}")); // u2 has their own allowance
        assertThat(seenPaths).hasSize(sent + 1);

        // Per tool: shared by everyone (u2 now hits it as well).
        systemLimits("{\"perUser\":10,\"perTool\":3,\"perCompany\":10}");
        invoker.setRateLimiter(new CompanyMcpRateLimiter());
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"1\"}"));
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"2\"}"));
        invoker.call(grantFor("u2"), "ticket_get", JSON.readTree("{\"id\":\"3\"}"));
        assertThatThrownBy(() -> invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"4\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("调用太频繁");

        // Per system for the company: everyone together.
        systemLimits("{\"perUser\":10,\"perTool\":10,\"perCompany\":3}");
        invoker.setRateLimiter(new CompanyMcpRateLimiter());
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"1\"}"));
        invoker.call(grantFor("u2"), "ticket_get", JSON.readTree("{\"id\":\"2\"}"));
        invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"3\"}"));
        assertThatThrownBy(() -> invoker.call(grantFor("u2"), "ticket_get", JSON.readTree("{\"id\":\"4\"}")))
                .isInstanceOf(McpToolException.class).hasMessageContaining("调用太频繁");

        // 0 turns a limit off; the debug panel shares the same limits.
        systemLimits("{\"perUser\":0,\"perTool\":0,\"perCompany\":0}");
        invoker.setRateLimiter(new CompanyMcpRateLimiter());
        for (int i = 0; i < 4; i++) {
            invoker.call(grant(), "ticket_get", JSON.readTree("{\"id\":\"" + i + "\"}"));
        }
        systemLimits("{\"perTool\":1}");
        invoker.setRateLimiter(new CompanyMcpRateLimiter());
        assertThat(invoker.debug("o1", JSON.readTree("{\"id\":\"9\"}"), "root").ok()).isTrue();
        var second = invoker.debug("o1", JSON.readTree("{\"id\":\"10\"}"), "root");
        assertThat(second.ok()).isFalse();
        assertThat(second.error()).contains("调用太频繁");
    }

    @Test
    void testingAConnectionSendsASafeRequestAndSaysWhyItFailed() {
        systems.save(new CompanyMcpSystem("s5", "探活", null, null, baseUrl + "/tickets", CompanyMcpSystem.AUTH_BEARER,
                "c:tok", "{\"allowPrivate\":true,\"hostWhitelist\":[\"127.0.0.1\"]}", true, "root", "root", NOW, NOW));
        var ok = invoker.testConnection("s5", null, "root");
        assertThat(ok.ok()).isTrue();
        assertThat(ok.httpStatus()).isEqualTo(200);
        assertThat(seenPaths.get(seenPaths.size() - 1)).isEqualTo("HEAD /api/tickets");
        assertThat(seenAuth.get(seenAuth.size() - 1)).isEqualTo("Bearer s3cret");
        assertThat(calls.rows.get(calls.rows.size() - 1).runKind()).isEqualTo("test");
        assertThat(calls.rows.get(calls.rows.size() - 1).tool()).isEqualTo("connection_test");

        // A refused credential is reachable but not OK.
        status.set(401);
        var denied = invoker.testConnection("s5", null, "root");
        assertThat(denied.ok()).isFalse();
        assertThat(denied.httpStatus()).isEqualTo(401);
        assertThat(denied.message()).contains("凭据被拒绝");
        // A path the server answers with 404 or 405 is still reachable.
        status.set(405);
        var method = invoker.testConnection("s5", "/other", "root");
        assertThat(method.ok()).isTrue();
        assertThat(seenPaths.get(seenPaths.size() - 1)).isEqualTo("HEAD /api/tickets/other");
        // A server error is not.
        status.set(503);
        assertThat(invoker.testConnection("s5", null, "root").ok()).isFalse();
        status.set(200);

        assertThatThrownBy(() -> invoker.testConnection("s5", "/tickets/{id}", "root"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invoker.testConnection("nope", null, "root"))
                .isInstanceOf(com.superagent.core.error.NotFoundException.class);
    }
}
