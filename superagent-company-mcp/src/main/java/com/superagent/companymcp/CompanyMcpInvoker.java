package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.api.companymcp.CompanyMcpDtos;
import com.superagent.core.companymcp.CompanyMcpCall;
import com.superagent.core.companymcp.CompanyMcpCallStore;
import com.superagent.core.companymcp.CompanyMcpCredentialStore;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpOperationStore;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.companymcp.CompanyMcpSystemStore;
import com.superagent.core.companymcp.CompanyMcpSystemTest;
import com.superagent.core.companymcp.CompanyMcpSystemTestStore;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.net.EgressDeniedException;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.permission.Decision;
import com.superagent.core.permission.Obligation;
import com.superagent.core.permission.PermissionRequest;
import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.TenantContext;
import com.superagent.permission.PermissionService;
import com.superagent.permission.SubjectResolver;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the company's built-in MCP tools for a run (docs/superagent-company-mcp.html §6, §16): which tools a run may
 * see, and one call — permission check by the unified permission module, then the defined HTTP operation with the
 * system's own credential, egress checks and host whitelist, a capped and clipped answer, and a call-log entry.
 * The model only ever names a tool and its arguments; the URL and headers are built here from the configuration.
 */
@Service
public class CompanyMcpInvoker {

    private static final Logger log = LoggerFactory.getLogger(CompanyMcpInvoker.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_]+)\\}");
    private static final Pattern SECRET_NAME = Pattern.compile("(?i).*(token|secret|password|passwd|key|credential|authorization).*");
    private static final int DEFAULT_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_MAX_BYTES = 16_000;
    private static final String RESOURCES_TOOL = "resources_list";

    private final CompanyMcpSystemStore systems;
    private final CompanyMcpOperationStore operations;
    private final CompanyMcpCallStore calls;
    private final PermissionService permissions;
    private final SubjectResolver subjects;
    private final CompanyMcpConfirmations confirmations;
    private CompanyMcpCredentialStore credentials; // null in tests without personal credentials
    private CompanyMcpRateLimiter rateLimiter; // null in tests without rate limits
    private CompanyMcpSystemTestStore tests; // null in tests
    private CompanyMcpOAuthService oauth; // null when OAuth isn't wired (tests that don't use it)
    private SecretCipher cipher; // null in tests without credentials
    private com.superagent.core.security.AgentActionRecorder actions; // null in tests: no security analytics

    @Autowired(required = false)
    void setActions(com.superagent.core.security.AgentActionRecorder actions) {
        this.actions = actions;
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public CompanyMcpInvoker(CompanyMcpSystemStore systems, CompanyMcpOperationStore operations,
                             CompanyMcpCallStore calls, PermissionService permissions, SubjectResolver subjects,
                             CompanyMcpConfirmations confirmations) {
        this.systems = systems;
        this.operations = operations;
        this.calls = calls;
        this.permissions = permissions;
        this.subjects = subjects;
        this.confirmations = confirmations;
    }

    @Autowired(required = false)
    void setCipher(SecretCipher cipher) {
        this.cipher = cipher;
    }

    @Autowired(required = false)
    void setCredentials(CompanyMcpCredentialStore credentials) {
        this.credentials = credentials;
    }

    @Autowired(required = false)
    void setRateLimiter(CompanyMcpRateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Autowired(required = false)
    void setTests(CompanyMcpSystemTestStore tests) {
        this.tests = tests;
    }

    @Autowired(required = false)
    void setOAuth(CompanyMcpOAuthService oauth) {
        this.oauth = oauth;
    }

    // --- what the run sees ---

    /** The enabled tools this run's initiator is allowed to invoke, as the model sees them. */
    public List<ObjectNode> toolsFor(McpGrants.Grant grant) {
        List<ObjectNode> out = new ArrayList<>();
        for (CompanyMcpOperation op : operations.list()) {
            if (!op.enabled()) {
                continue;
            }
            CompanyMcpSystem sys = systems.find(op.systemId()).orElse(null);
            if (sys == null || !sys.enabled()) {
                continue;
            }
            if (decide(grant, sys, op).allowed()) {
                out.add(toolDef(op, sys));
            }
        }
        if (!out.isEmpty()) {
            out.add(resourcesToolDef()); // the inventory tool: useful only when there is something to list
        }
        return out;
    }

    /** Every enabled tool of every enabled resource, as SuperAgent's own MCP shows them (the admin capability list). */
    public List<ObjectNode> allTools() {
        List<ObjectNode> out = new ArrayList<>();
        for (CompanyMcpSystem sys : systems.list()) {
            if (!sys.enabled()) {
                continue;
            }
            for (CompanyMcpOperation op : operations.ofSystem(sys.id())) {
                if (op.enabled()) {
                    out.add(toolDef(op, sys));
                }
            }
        }
        if (!out.isEmpty()) {
            out.add(resourcesToolDef());
        }
        return out;
    }

    /** Whether the company defines a tool with this name (so the MCP endpoint routes the call here). */
    public boolean hasTool(String name) {
        return RESOURCES_TOOL.equals(name) || (name != null && operations.findByKey(name).isPresent());
    }

    private static ObjectNode resourcesToolDef() {
        ObjectNode t = JSON.createObjectNode();
        t.put("name", RESOURCES_TOOL);
        t.put("description", "列出当前可用的资源（数据库、Kafka 等）及其工具：名称、类型、说明、工具名与用途。"
                + "不确定该用哪个数据源或哪个工具时先调用它。");
        ObjectNode input = JSON.createObjectNode();
        input.put("type", "object");
        input.putObject("properties");
        t.set("inputSchema", input);
        return t;
    }

    /** The resources and tools this run's initiator may use, as text the model can read. */
    private String resourcesText(McpGrants.Grant grant) {
        Map<String, CompanyMcpSystem> byId = new LinkedHashMap<>();
        for (CompanyMcpSystem sys : systems.list()) {
            if (sys.enabled()) {
                byId.put(sys.id(), sys);
            }
        }
        Map<String, List<CompanyMcpOperation>> tools = new LinkedHashMap<>();
        for (CompanyMcpOperation op : operations.list()) {
            if (!op.enabled()) {
                continue;
            }
            CompanyMcpSystem sys = byId.get(op.systemId());
            if (sys == null || !decide(grant, sys, op).allowed()) {
                continue;
            }
            tools.computeIfAbsent(sys.id(), k -> new ArrayList<>()).add(op);
        }
        if (tools.isEmpty()) {
            return "当前没有可用的资源。";
        }
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, List<CompanyMcpOperation>> e : tools.entrySet()) {
            CompanyMcpSystem sys = byId.get(e.getKey());
            String head = "- " + sys.name() + "（" + typeLabel(sys) + "）";
            if (sys.description() != null && !sys.description().isBlank()) {
                head += "：" + sys.description();
            }
            lines.add(head);
            for (CompanyMcpOperation op : e.getValue()) {
                String desc = op.description() == null || op.description().isBlank() ? op.name() : op.description();
                lines.add("  - " + op.key() + "（" + op.risk() + "）：" + desc);
            }
        }
        return "当前可用的资源和工具：\n" + String.join("\n", lines);
    }

    /** The resource type in words, as tool descriptions name it. */
    private static String typeLabel(CompanyMcpSystem sys) {
        return switch (CompanyMcpProtocols.typeOf(sys)) {
            case CompanyMcpProtocols.TYPE_MYSQL -> "MySQL";
            case CompanyMcpProtocols.TYPE_POSTGRESQL -> "PostgreSQL";
            case CompanyMcpProtocols.TYPE_KAFKA -> "Kafka";
            case CompanyMcpProtocols.TYPE_GRPC -> "gRPC";
            case CompanyMcpProtocols.SQL -> "SQL";
            default -> "HTTP";
        };
    }

    /** The tool definition with the resource it belongs to named in the description (the model picks by this). */
    private static ObjectNode toolDef(CompanyMcpOperation op, CompanyMcpSystem sys) {
        ObjectNode t = toolDef(op);
        if (sys != null) {
            String prefix = typeLabel(sys) + " 资源「" + sys.name() + "」";
            if (sys.description() != null && !sys.description().isBlank()) {
                prefix += "（" + sys.description() + "）";
            }
            t.put("description", prefix + "：" + t.path("description").asText(""));
        }
        return t;
    }

    public static ObjectNode toolDef(CompanyMcpOperation op) {
        ObjectNode t = JSON.createObjectNode();
        t.put("name", op.key());
        String desc = op.description() == null || op.description().isBlank() ? op.name() : op.description();
        t.put("description", desc == null ? op.key() : desc);
        ObjectNode input = JSON.createObjectNode();
        input.put("type", "object");
        JsonNode schema = parse(op.paramsSchema());
        JsonNode props = schema == null ? null : schema.path("properties");
        ObjectNode clean = JSON.createObjectNode();
        if (props != null && props.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = props.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!e.getKey().startsWith("x-")) {
                    clean.set(e.getKey(), e.getValue());
                }
            }
        }
        input.set("properties", clean);
        ArrayNode required = input.putArray("required");
        if (schema != null && schema.path("required").isArray()) {
            for (JsonNode r : schema.path("required")) {
                required.add(r.asText(""));
            }
        }
        t.set("inputSchema", input);
        return t;
    }

    // --- one call ---

    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        JsonNode arguments = args == null || args.isNull() ? JSON.createObjectNode() : args;
        if (RESOURCES_TOOL.equals(name)) {
            return McpToolResult.ok(resourcesText(grant));
        }
        CompanyMcpOperation op = operations.findByKey(name).orElse(null);
        if (op == null) {
            throw new McpToolException("Unknown tool: " + name);
        }
        CompanyMcpSystem system = systems.find(op.systemId()).orElse(null);
        if (system == null || !system.enabled() || !op.enabled()) {
            record(grant, system, op, false, "工具未启用", CompanyMcpCall.STATUS_DENIED, null, 0, arguments, null);
            throw new com.superagent.runtime.mcp.McpToolDeniedException("工具目前没有启用：" + name);
        }
        Decision decision = decide(grant, system, op);
        if (!decision.allowed()) {
            record(grant, system, op, false, decision.reason(), CompanyMcpCall.STATUS_DENIED, null, 0, arguments, null);
            throw new com.superagent.runtime.mcp.McpToolDeniedException("没有权限调用 " + name + "：" + decision.reason());
        }
        String confirmedBy = null;
        boolean needsConfirm = !CompanyMcpOperation.RISK_READ.equals(op.risk())
                || decision.obligations().stream().anyMatch(o -> Obligation.REQUIRE_CONFIRM.equals(o.type()));
        if (needsConfirm) {
            CompanyMcpConfirmations.Outcome outcome = confirmations.require(grant, system, op, arguments);
            if (!outcome.confirmed()) {
                record(grant, system, op, true, outcome.reason(), CompanyMcpCall.STATUS_DENIED, null, 0, arguments,
                        null);
                throw new com.superagent.runtime.mcp.McpToolDeniedException(outcome.reason());
            }
            confirmedBy = outcome.confirmedBy();
        }
        long started = System.nanoTime();
        try {
            Raw raw = execute(system, op, arguments, grant.owner(), decision);
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(grant, system, op, true, decision.reason(), CompanyMcpCall.STATUS_OK, raw.status(), ms, arguments,
                    confirmedBy);
            return McpToolResult.ok(raw.text());
        } catch (RateLimited e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(grant, system, op, true, e.getMessage(), CompanyMcpCall.STATUS_DENIED, null, ms, arguments,
                    confirmedBy);
            throw new McpToolException(e.getMessage());
        } catch (ToolFailure e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(grant, system, op, true, e.getMessage(), CompanyMcpCall.STATUS_ERROR, e.status, ms, arguments,
                    confirmedBy);
            throw new McpToolException(e.getMessage());
        } catch (RuntimeException e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            log.warn("company mcp tool {} failed: {}", name, e.toString());
            record(grant, system, op, true, "调用失败", CompanyMcpCall.STATUS_ERROR, null, ms, arguments, confirmedBy);
            throw new McpToolException("调用失败：" + name);
        }
    }

    /**
     * A test call from the administrator's debug panel: the same execution path as a real call (network, credential,
     * interceptor and result shaping) with the administrator as the initiator. No tool permission check (drafts and
     * disabled systems can be tried too); the call log marks it {@code debug}.
     */
    public CompanyMcpDtos.DebugResult debug(String operationId, JsonNode args, String actor) {
        return debug(operationId, args, actor, false);
    }

    /**
     * {@code confirm}: the administrator clicked "确认执行" for this call; required for write / destructive tools,
     * each time (§15.5).
     */
    public CompanyMcpDtos.DebugResult debug(String operationId, JsonNode args, String actor, boolean confirm) {
        CompanyMcpOperation op = operations.find(operationId)
                .orElseThrow(() -> new NotFoundException("操作不存在：" + operationId));
        CompanyMcpSystem system = systems.find(op.systemId())
                .orElseThrow(() -> new NotFoundException("系统不存在：" + op.systemId()));
        if (!CompanyMcpOperation.RISK_READ.equals(op.risk()) && !confirm) {
            throw new IllegalArgumentException("写 / 高危工具的调试调用需要先点「确认执行」");
        }
        String confirmedBy = CompanyMcpOperation.RISK_READ.equals(op.risk()) ? null : actor;
        JsonNode arguments = args == null || args.isNull() ? JSON.createObjectNode() : args;
        Decision allowed = Decision.allow(Decision.SOURCE_HARD, "调试", null);
        long started = System.nanoTime();
        try {
            Raw raw = execute(system, op, arguments, actor, allowed);
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(actor, null, "debug", system, op, true, "调试", CompanyMcpCall.STATUS_OK, raw.status(), ms,
                    arguments, confirmedBy);
            return new CompanyMcpDtos.DebugResult(true, raw.status(), raw.text(), null, ms);
        } catch (RateLimited e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(actor, null, "debug", system, op, true, e.getMessage(), CompanyMcpCall.STATUS_DENIED, null, ms,
                    arguments, confirmedBy);
            return new CompanyMcpDtos.DebugResult(false, null, null, e.getMessage(), ms);
        } catch (ToolFailure e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            record(actor, null, "debug", system, op, true, e.getMessage(), CompanyMcpCall.STATUS_ERROR, e.status, ms,
                    arguments, confirmedBy);
            return new CompanyMcpDtos.DebugResult(false, e.status, null, e.getMessage(), ms);
        } catch (RuntimeException e) {
            long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            log.warn("company mcp debug call {} failed: {}", op.key(), e.toString());
            record(actor, null, "debug", system, op, true, "调用失败", CompanyMcpCall.STATUS_ERROR, null, ms,
                    arguments, confirmedBy);
            return new CompanyMcpDtos.DebugResult(false, null, null, "调用失败", ms);
        }
    }

    /**
     * "测试连接": one request with no side effect ({@code HEAD} on the system's address, or a path given by the
     * administrator) through the same network, credential and egress checks as a real call. Reachable means the
     * system answered with anything but a server error or a refused credential; the result says which.
     */
    public CompanyMcpDtos.SystemTestResult testConnection(String systemId, String path, String actor) {
        CompanyMcpSystem system = systems.find(systemId)
                .orElseThrow(() -> new NotFoundException("系统不存在：" + systemId));
        String p = path == null || path.isBlank() ? "" : path.strip();
        if (!p.isEmpty() && (!p.startsWith("/") || p.contains("{") || p.chars().anyMatch(Character::isWhitespace))) {
            throw new IllegalArgumentException("测试路径需以 / 开头，不带占位符或空格");
        }
        String protocol = CompanyMcpProtocols.of(system);
        if (!CompanyMcpProtocols.HTTP.equals(protocol)) {
            return testProtocol(system, protocol, actor);
        }
        CompanyMcpOperation probe = new CompanyMcpOperation("__test__", system.id(), "connection_test", "测试连接",
                null, "HEAD", p, null, null, CompanyMcpOperation.RISK_READ, true, actor, actor, null, null);
        Decision allowed = Decision.allow(Decision.SOURCE_HARD, "测试连接", null);
        long started = System.nanoTime();
        boolean ok;
        Integer status;
        String message;
        try {
            Raw raw = execute(system, probe, JSON.createObjectNode(), actor, allowed);
            status = raw.status();
            ok = true;
            message = "连接正常（HTTP " + status + "）";
        } catch (RateLimited e) {
            status = null;
            ok = false;
            message = e.getMessage();
        } catch (ToolFailure e) {
            status = e.status;
            if (status == null) {
                ok = false;
                message = e.getMessage();
            } else if (status == 401 || status == 403 || status == 407) {
                ok = false;
                message = "连得上，但凭据被拒绝（HTTP " + status + "），请检查认证方式和凭据";
            } else if (status >= 500) {
                ok = false;
                message = "系统返回服务器错误（HTTP " + status + "）";
            } else {
                ok = true;
                message = "连得上（HTTP " + status + "，这个路径不支持 HEAD 或不存在，不影响工具调用）";
            }
        } catch (RuntimeException e) {
            log.warn("company mcp connection test {} failed: {}", systemId, e.toString());
            status = null;
            ok = false;
            message = "连接失败";
        }
        long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
        record(actor, null, "test", system, probe, true, message,
                ok ? CompanyMcpCall.STATUS_OK : CompanyMcpCall.STATUS_ERROR, status, ms, null, null);
        CompanyMcpSystemTest saved = new CompanyMcpSystemTest(system.id(), ok, status, message, ms, actor, Instant.now());
        if (tests != null) {
            tests.save(saved);
        }
        return new CompanyMcpDtos.SystemTestResult(ok, status, message, ms, saved.testedAt());
    }

    /** "Test connection" for a gRPC or database system: reachability with the same network and credential checks. */
    private CompanyMcpDtos.SystemTestResult testProtocol(CompanyMcpSystem system, String protocol, String actor) {
        boolean grpc = CompanyMcpProtocols.GRPC.equals(protocol);
        boolean kafka = CompanyMcpProtocols.KAFKA.equals(protocol);
        CompanyMcpOperation probe = new CompanyMcpOperation("__test__", system.id(), "connection_test", "测试连接",
                null, grpc ? "RPC" : kafka ? "KAFKA" : "SQL", "", null, null, CompanyMcpOperation.RISK_READ, true,
                actor, actor, null, null);
        long started = System.nanoTime();
        boolean ok;
        String message;
        try {
            JsonNode cfg = parse(system.configJson());
            long timeout = clamp(cfg == null ? DEFAULT_TIMEOUT_MS : cfg.path("timeoutMs").asLong(DEFAULT_TIMEOUT_MS),
                    200, 60_000);
            if (grpc) {
                CompanyMcpGrpc.ping(system, timeout);
                message = "连接正常（gRPC）";
            } else if (kafka) {
                String[] login = basicLogin(system, "Kafka");
                CompanyMcpKafka.ping(system, login[0], login[1], timeout);
                message = "连接正常（Kafka）";
            } else {
                String[] login = basicLogin(system, "数据库");
                CompanyMcpDatabase.ping(system, login[0], login[1], timeout);
                message = "连接正常（数据库）";
            }
            ok = true;
        } catch (CompanyMcpGrpc.Failure | CompanyMcpDatabase.Failure | CompanyMcpKafka.Failure e) {
            ok = false;
            message = e.getMessage();
        } catch (ToolFailure e) {
            ok = false;
            message = e.getMessage();
        } catch (RuntimeException e) {
            log.warn("company mcp connection test {} failed: {}", system.id(), e.toString());
            ok = false;
            message = "连接失败";
        }
        long ms = Math.max(0, (System.nanoTime() - started) / 1_000_000);
        record(actor, null, "test", system, probe, true, message,
                ok ? CompanyMcpCall.STATUS_OK : CompanyMcpCall.STATUS_ERROR, null, ms, null, null);
        CompanyMcpSystemTest saved = new CompanyMcpSystemTest(system.id(), ok, null, message, ms, actor, Instant.now());
        if (tests != null) {
            tests.save(saved);
        }
        return new CompanyMcpDtos.SystemTestResult(ok, null, message, ms, saved.testedAt());
    }

    Decision decide(McpGrants.Grant grant, CompanyMcpSystem sys, CompanyMcpOperation op) {
        Subject subject;
        try {
            subject = subjects.resolve(grant.owner(), grant.agentId());
        } catch (RuntimeException e) {
            return Decision.deny(Decision.SOURCE_HARD, "无法确认发起人身份", null);
        }
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("systemId", sys.id());
        attributes.put("risk", op.risk());
        attributes.put("enabled", op.enabled() && sys.enabled());
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("runKind", grant.kind().name().toLowerCase(Locale.ROOT));
        if (grant.agentId() != null) {
            context.put("agentId", grant.agentId());
        }
        return permissions.check(new PermissionRequest(subject, CompanyMcpPermissions.INVOKE,
                new ResourceRef(CompanyMcpPermissions.TYPE, op.key(), attributes), context));
    }

    private record Raw(Integer status, String text) {
    }

    private static final class ToolFailure extends RuntimeException {
        final Integer status;

        ToolFailure(Integer status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** The call was refused by the rate limiter before anything went out (docs §5.9 step 8). */
    private static final class RateLimited extends RuntimeException {
        RateLimited(String message) {
            super(message);
        }
    }

    private Raw execute(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, String userId,
                        Decision decision) {
        JsonNode cfg = parse(system.configJson());
        boolean allowPrivate = cfg != null && cfg.path("allowPrivate").asBoolean(false);
        long timeout = clamp(cfg == null ? DEFAULT_TIMEOUT_MS : cfg.path("timeoutMs").asLong(DEFAULT_TIMEOUT_MS), 200, 60_000);
        long maxBytes = clamp(cfg == null ? DEFAULT_MAX_BYTES : cfg.path("maxResultBytes").asLong(DEFAULT_MAX_BYTES),
                256, 200_000);
        for (Obligation o : decision.obligations()) {
            if (Obligation.MAX_RESULT_BYTES.equals(o.type()) && o.value() instanceof Number n) {
                maxBytes = Math.min(maxBytes, clamp(n.longValue(), 256, 200_000));
            }
        }
        JsonNode schema = parse(op.paramsSchema());
        JsonNode props = schema != null && schema.path("properties").isObject() ? schema.path("properties")
                : JSON.createObjectNode();
        JsonNode locations = schema != null && schema.path("x-locations").isObject() ? schema.path("x-locations")
                : JSON.createObjectNode();
        if (!args.isObject()) {
            throw new ToolFailure(null, "参数必须是对象");
        }
        if (schema != null && schema.path("required").isArray()) {
            for (JsonNode r : schema.path("required")) {
                String key = r.asText("");
                if (!key.isBlank()) {
                    JsonNode v = args.get(key);
                    if (missing(v)) {
                        throw new ToolFailure(null, "缺少参数：" + key);
                    }
                }
            }
        }
        String protocol = CompanyMcpProtocols.of(system);
        if (CompanyMcpProtocols.GRPC.equals(protocol)) {
            return executeGrpc(system, op, args, cfg, timeout, maxBytes, userId);
        }
        if (CompanyMcpProtocols.SQL.equals(protocol)) {
            return executeSql(system, op, args, cfg, maxBytes, userId);
        }
        if (CompanyMcpProtocols.KAFKA.equals(protocol)) {
            return executeKafka(system, op, args, cfg, timeout, maxBytes, userId);
        }
        // Path: only declared placeholders are substituted, each URL-encoded as one segment.
        StringBuilder path = new StringBuilder();
        String template = op.path();
        Matcher pm = PLACEHOLDER.matcher(template);
        int last = 0;
        while (pm.find()) {
            path.append(template, last, pm.start());
            String p = pm.group(1);
            JsonNode v = args.get(p);
            if (missing(v)) {
                throw new ToolFailure(null, "缺少路径参数：" + p);
            }
            path.append(encodePath(v.asText()));
            last = pm.end();
        }
        path.append(template.substring(last));
        StringBuilder base = new StringBuilder(system.baseUrl() == null ? "" : system.baseUrl());
        while (base.length() > 0 && base.charAt(base.length() - 1) == '/') {
            base.setLength(base.length() - 1);
        }
        StringBuilder query = new StringBuilder();
        Map<String, String> headers = new LinkedHashMap<>();
        ObjectNode body = JSON.createObjectNode();
        for (Iterator<Map.Entry<String, JsonNode>> it = args.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String k = e.getKey();
            JsonNode v = e.getValue();
            if (missing(v)) {
                continue;
            }
            String loc = locations.path(k).asText("");
            if (loc.isBlank()) {
                if (template.contains("{" + k + "}")) {
                    loc = "path";
                } else if ("GET".equals(op.method()) || "DELETE".equals(op.method())) {
                    loc = "query";
                } else {
                    loc = "body";
                }
            }
            switch (loc) {
                case "path" -> { /* substituted above */ }
                case "query" -> appendQuery(query, k, v);
                case "header" -> headers.put(k, v.asText());
                case "body" -> body.set(k, v);
                default -> throw new ToolFailure(null, "未知的参数位置：" + loc);
            }
        }
        if (cfg != null && cfg.path("headers").isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = cfg.path("headers").fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                headers.put(e.getKey(), e.getValue().asText());
            }
        }
        applyAuth(system, cfg, headers, query, userId, op.risk());
        applyIdentityPassthrough(cfg, headers, userId);
        String finalUrl = base.toString() + path + (query.length() > 0 ? "?" + query : "");
        URI uri;
        try {
            uri = (allowPrivate ? EgressGuard.ANY : EgressGuard.PUBLIC_ONLY).check(finalUrl);
        } catch (EgressDeniedException e) {
            throw new ToolFailure(null, "不允许访问这个地址：" + e.getMessage());
        }
        checkHostWhitelist(cfg, uri.getHost());
        checkRateLimit(system, op, cfg, userId);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeout));
        String bodyText = null;
        if (!body.isEmpty() && !"GET".equals(op.method())) {
            try {
                bodyText = JSON.writeValueAsString(body);
            } catch (IOException e) {
                throw new ToolFailure(null, "无法生成请求内容");
            }
            headers.putIfAbsent("Content-Type", "application/json");
        }
        headers.forEach(builder::header);
        if ("GET".equals(op.method())) {
            builder.GET();
        } else {
            builder.method(op.method(), bodyText == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(bodyText, StandardCharsets.UTF_8));
        }
        HttpResponse<InputStream> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ToolFailure(null, "请求超时");
        } catch (IOException e) {
            throw new ToolFailure(null, "连接失败");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolFailure(null, "请求被中断");
        }
        String text;
        boolean truncated;
        try (InputStream in = response.body()) {
            byte[] bytes = in.readNBytes((int) maxBytes + 1);
            truncated = bytes.length > maxBytes;
            text = new String(bytes, 0, Math.min(bytes.length, (int) maxBytes), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToolFailure(response.statusCode(), "读取响应失败");
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            String excerpt = text == null ? "" : text.strip();
            if (excerpt.length() > 300) {
                excerpt = excerpt.substring(0, 300);
            }
            throw new ToolFailure(status, "HTTP " + status + (excerpt.isBlank() ? "" : "：" + excerpt));
        }
        if (truncated) {
            text = text + "\n…（结果过长，已截断）";
        }
        return new Raw(status, text == null || text.isBlank() ? "（空响应）" : text);
    }

    private void checkRateLimit(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode cfg, String userId) {
        if (rateLimiter != null) {
            String limited = rateLimiter.acquire(TenantContext.require(), system.id(), op.id(), op.key(), userId, cfg);
            if (limited != null) {
                throw new RateLimited(limited);
            }
        }
    }

    private Raw executeGrpc(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, JsonNode cfg, long timeout,
                            long maxBytes, String userId) {
        try {
            CompanyMcpGrpc.checkNetwork(system);
        } catch (CompanyMcpGrpc.Failure e) {
            throw new ToolFailure(null, e.getMessage());
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (cfg != null && cfg.path("headers").isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = cfg.path("headers").fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                headers.put(e.getKey(), e.getValue().asText());
            }
        }
        StringBuilder query = new StringBuilder();
        applyAuth(system, cfg, headers, query, userId, op.risk());
        if (query.length() > 0) {
            throw new ToolFailure(null, "gRPC 不支持 query 参数认证");
        }
        applyIdentityPassthrough(cfg, headers, userId);
        checkRateLimit(system, op, cfg, userId);
        try {
            return new Raw(null, CompanyMcpGrpc.invoke(system, op, args, headers, timeout, maxBytes).text());
        } catch (CompanyMcpGrpc.Failure e) {
            throw new ToolFailure(null, e.getMessage());
        }
    }

    private Raw executeSql(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, JsonNode cfg,
                           long maxBytes, String userId) {
        if (!CompanyMcpOperation.RISK_READ.equals(op.risk())) {
            throw new ToolFailure(null, "数据库操作只允许只读查询");
        }
        String[] login = basicLogin(system, "数据库");
        checkRateLimit(system, op, cfg, userId);
        try {
            String m = op.method() == null ? "" : op.method().strip().toUpperCase(Locale.ROOT);
            if (CompanyMcpMethods.SQL_QUERY.equals(m)) {
                Integer limit = args.path("limit").isNumber() ? args.path("limit").asInt() : null;
                return new Raw(null, CompanyMcpDatabase.queryAny(system, args.path("sql").asText(""), limit,
                        login[0], login[1], maxBytes).text());
            }
            if (CompanyMcpMethods.SQL_TABLES.equals(m)) {
                return new Raw(null, CompanyMcpDatabase.tables(system, login[0], login[1], maxBytes).text());
            }
            if (CompanyMcpMethods.SQL_DESCRIBE.equals(m)) {
                return new Raw(null, CompanyMcpDatabase.describe(system, args.path("table").asText(""),
                        login[0], login[1], maxBytes).text());
            }
            return new Raw(null, CompanyMcpDatabase.query(system, op, args, login[0], login[1], maxBytes).text());
        } catch (CompanyMcpDatabase.Failure e) {
            throw new ToolFailure(null, e.getMessage());
        }
    }

    private Raw executeKafka(CompanyMcpSystem system, CompanyMcpOperation op, JsonNode args, JsonNode cfg,
                             long timeout, long maxBytes, String userId) {
        String[] login = basicLogin(system, "Kafka");
        checkRateLimit(system, op, cfg, userId);
        try {
            return new Raw(null, CompanyMcpKafka.execute(system, op, args, login[0], login[1], maxBytes, timeout).text());
        } catch (CompanyMcpKafka.Failure e) {
            throw new ToolFailure(null, e.getMessage());
        }
    }

    /** The username / password of a Basic (or Kafka SASL) credential, stored as {@code 用户名:密码}. */
    private String[] basicLogin(CompanyMcpSystem system, String label) {
        String method = system.authMethod() == null ? CompanyMcpSystem.AUTH_NONE : system.authMethod();
        if (CompanyMcpSystem.AUTH_BASIC.equals(method)) {
            String secret = companySecret(system);
            int colon = secret.indexOf(':');
            if (colon < 0) {
                throw new ToolFailure(null, label + "凭据需为 用户名:密码");
            }
            return new String[]{secret.substring(0, colon), secret.substring(colon + 1)};
        }
        if (!CompanyMcpSystem.AUTH_NONE.equals(method)) {
            throw new ToolFailure(null, label + "只支持「不认证」或「Basic（用户名:密码）」认证");
        }
        return new String[]{null, null};
    }

    /**
     * Attaches the credential the call runs with (docs §5.9 step 5, §5.5): the company's own for the shared methods,
     * the initiator's personal token for {@code PERSONAL_TOKEN}, and for {@code SHARED_AND_PERSONAL} the company's on
     * reads and the initiator's own on writes and destructive calls.
     */
    private void applyAuth(CompanyMcpSystem system, JsonNode cfg, Map<String, String> headers, StringBuilder query,
                           String userId, String risk) {
        String method = system.authMethod() == null ? CompanyMcpSystem.AUTH_NONE : system.authMethod();
        if (CompanyMcpSystem.AUTH_NONE.equals(method)) {
            return;
        }
        if (CompanyMcpSystem.AUTH_OAUTH.equals(method)) {
            applyToken(cfg, headers, query, oauthToken(system, userId));
            return;
        }
        if (CompanyMcpSystem.AUTH_PERSONAL_TOKEN.equals(method) || CompanyMcpSystem.AUTH_SHARED_AND_PERSONAL.equals(method)) {
            boolean personal = CompanyMcpSystem.AUTH_PERSONAL_TOKEN.equals(method)
                    || !CompanyMcpOperation.RISK_READ.equals(risk);
            String token = personal ? personalToken(system, userId) : companySecret(system);
            applyToken(cfg, headers, query, token);
            return;
        }
        String secret = companySecret(system);
        switch (method) {
            case CompanyMcpSystem.AUTH_BEARER -> headers.put("Authorization", "Bearer " + secret);
            case CompanyMcpSystem.AUTH_API_KEY_HEADER -> headers.put(cfg == null ? "X-API-Key"
                    : cfg.path("headerName").asText("X-API-Key"), secret);
            case CompanyMcpSystem.AUTH_API_KEY_QUERY -> appendQuery(query, cfg == null ? "api_key"
                    : cfg.path("queryParam").asText("api_key"), JSON.getNodeFactory().textNode(secret));
            case CompanyMcpSystem.AUTH_BASIC -> headers.put("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));
            default -> throw new ToolFailure(null, "不支持的认证方式");
        }
    }

    private void applyToken(JsonNode cfg, Map<String, String> headers, StringBuilder query, String token) {
        String headerName = cfg == null ? "" : cfg.path("headerName").asText("");
        String queryParam = cfg == null ? "" : cfg.path("queryParam").asText("");
        if (!queryParam.isBlank()) {
            appendQuery(query, queryParam, JSON.getNodeFactory().textNode(token));
        } else if (!headerName.isBlank()) {
            headers.put(headerName, token);
        } else {
            headers.put("Authorization", "Bearer " + token);
        }
    }

    /** The initiator's own OAuth access token, renewed when due; without one they are sent to Connectors. */
    private String oauthToken(CompanyMcpSystem system, String userId) {
        if (userId == null || userId.isBlank()) {
            throw new ToolFailure(null, "这个系统需要你用个人账号授权");
        }
        CompanyMcpOAuthApp app = CompanyMcpOAuthApp.of(system.configJson());
        if (app == null || !app.usable()) {
            throw new ToolFailure(null, "这个系统还没有配置 OAuth 应用，请联系管理员");
        }
        if (oauth == null) {
            throw new ToolFailure(null, "OAuth 授权组件不可用，请联系管理员");
        }
        return oauth.accessToken(system, userId)
                .orElseThrow(() -> new ToolFailure(null,
                        "需要你的 OAuth 授权：" + system.name() + " 还没连接或授权已过期，请到「连接器」页授权后再试"));
    }

    private String companySecret(CompanyMcpSystem system) {
        String secret = decrypt(system.credentialCipher());
        if (secret == null || secret.isBlank()) {
            throw new ToolFailure(null, "系统没有配置凭据");
        }
        return secret;
    }

    /** The initiator's own token for this system; without it the agent is told to ask them to connect in Connectors. */
    private String personalToken(CompanyMcpSystem system, String userId) {
        if (userId == null || userId.isBlank() || credentials == null) {
            throw new ToolFailure(null, "这个系统需要你的个人令牌");
        }
        var cred = credentials.find(system.id(), userId);
        if (cred.isEmpty()) {
            throw new ToolFailure(null, "需要你的个人令牌：" + system.name() + " 还没连接，请到「连接器」页连接后再试");
        }
        String token = decrypt(cred.get().secretCipher());
        if (token == null || token.isBlank()) {
            throw new ToolFailure(null, "个人令牌无法解密，请到「连接器」页重新填写");
        }
        return token;
    }

    private void applyIdentityPassthrough(JsonNode cfg, Map<String, String> headers, String userId) {
        if (cfg == null || !cfg.path("identityPassthrough").asBoolean(false)) {
            return;
        }
        if (userId == null || userId.isBlank()) {
            throw new ToolFailure(null, "身份透传需要发起人");
        }
        String key = decrypt(cfg.path("identitySecretCipher").asText(""));
        if (key == null || key.isBlank()) {
            throw new ToolFailure(null, "身份透传缺少签名密钥");
        }
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        headers.put("X-SuperAgent-User", userId);
        headers.put("X-SuperAgent-Timestamp", timestamp);
        headers.put("X-SuperAgent-Signature", hmacHex(key, userId + "\n" + timestamp));
    }

    private static void checkHostWhitelist(JsonNode cfg, String host) {
        JsonNode list = cfg == null ? null : cfg.path("hostWhitelist");
        if (list == null || !list.isArray() || list.isEmpty()) {
            return;
        }
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        for (JsonNode entry : list) {
            String e = entry.asText("").strip().toLowerCase(Locale.ROOT);
            if (e.startsWith(".")) {
                e = e.substring(1);
            }
            if (!e.isEmpty() && (h.equals(e) || h.endsWith("." + e))) {
                return;
            }
        }
        throw new ToolFailure(null, "主机不在白名单内：" + h);
    }

    private String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) {
            return null;
        }
        if (cipher == null) {
            throw new ToolFailure(null, "没有可用的加密组件，无法读取凭据");
        }
        try {
            return cipher.decrypt(cipherText);
        } catch (IllegalStateException e) {
            throw new ToolFailure(null, "凭据无法解密，请重新填写");
        }
    }

    private static String hmacHex(String key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 is always available", e);
        }
    }

    private static void appendQuery(StringBuilder query, String key, JsonNode value) {
        String k = URLEncoder.encode(key, StandardCharsets.UTF_8);
        if (value.isArray()) {
            for (JsonNode item : value) {
                appendOne(query, k, item.asText());
            }
        } else {
            appendOne(query, k, value.asText());
        }
    }

    private static void appendOne(StringBuilder query, String encodedKey, String value) {
        if (query.length() > 0) {
            query.append('&');
        }
        query.append(encodedKey).append('=').append(URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8));
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean missing(JsonNode v) {
        return v == null || v.isNull() || (v.isTextual() && v.asText().isBlank());
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(raw);
        } catch (IOException e) {
            return null;
        }
    }

    private void record(McpGrants.Grant grant, CompanyMcpSystem sys, CompanyMcpOperation op, boolean allowed,
                        String reason, String status, Integer httpStatus, long ms, JsonNode args, String confirmedBy) {
        record(grant.owner(), grant.agentId(), grant.kind().name().toLowerCase(Locale.ROOT), grant.sessionId(),
                grant.taskId(), sys, op, allowed, reason, status, httpStatus, ms, args, confirmedBy);
    }

    private void record(String userId, String agentId, String runKind, CompanyMcpSystem sys, CompanyMcpOperation op,
                        boolean allowed, String reason, String status, Integer httpStatus, long ms, JsonNode args,
                        String confirmedBy) {
        record(userId, agentId, runKind, null, null, sys, op, allowed, reason, status, httpStatus, ms, args, confirmedBy);
    }

    private void record(String userId, String agentId, String runKind, String sessionId, String taskId,
                        CompanyMcpSystem sys, CompanyMcpOperation op, boolean allowed, String reason, String status,
                        Integer httpStatus, long ms, JsonNode args, String confirmedBy) {
        Instant now = Instant.now();
        try {
            calls.append(new CompanyMcpCall(UUID.randomUUID().toString(), sys == null ? null : sys.id(),
                    op == null ? null : op.id(), op == null ? "?" : op.key(), userId, agentId,
                    runKind, allowed, reason, status, httpStatus, ms, digest(args), now, confirmedBy));
        } catch (RuntimeException e) {
            log.warn("company mcp call log write failed: {}", e.toString());
        }
        if (actions == null || "debug".equals(runKind) || "test".equals(runKind)) {
            return;
        }
        try {
            String access = op != null && CompanyMcpOperation.RISK_READ.equals(op.risk())
                    ? com.superagent.core.security.AgentAction.READ : com.superagent.core.security.AgentAction.WRITE;
            String outcome = !allowed ? com.superagent.core.security.AgentAction.DENIED
                    : CompanyMcpCall.STATUS_OK.equals(status)
                        ? (confirmedBy != null ? com.superagent.core.security.AgentAction.CONFIRMED
                            : com.superagent.core.security.AgentAction.OK)
                        : com.superagent.core.security.AgentAction.FAILED;
            String target = sys == null && op == null ? null
                    : ((sys == null ? "" : sys.name() + " · ") + (op == null ? "?" : op.name()));
            if (target != null && target.length() > 255) {
                target = target.substring(0, 255);
            }
            String why = reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason;
            actions.record(new com.superagent.core.security.AgentAction(UUID.randomUUID().toString(), now, userId,
                    agentId, runKind, sessionId, taskId, null, "company_mcp", op == null ? null : op.key(), access,
                    target, outcome, CompanyMcpCall.STATUS_OK.equals(status) && allowed && confirmedBy == null ? null : why,
                    sys != null && CompanyMcpSystem.personal(sys.authMethod())
                            ? com.superagent.core.security.AgentAction.PERSONAL
                            : com.superagent.core.security.AgentAction.SHARED));
        } catch (RuntimeException e) {
            log.debug("agent action not recorded for company mcp {}: {}", op == null ? "?" : op.key(), e.toString());
        }
    }

    static String digest(JsonNode args) {
        if (args == null || !args.isObject()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Iterator<Map.Entry<String, JsonNode>> it = args.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (sb.length() > 0) {
                sb.append(' ');
            }
            String value = SECRET_NAME.matcher(e.getKey()).matches() ? "[redacted]" : e.getValue().toString();
            if (value.length() > 80) {
                value = value.substring(0, 80) + "…";
            }
            sb.append(e.getKey()).append('=').append(value);
        }
        return sb.length() > 400 ? sb.substring(0, 400) : sb.toString();
    }
}
