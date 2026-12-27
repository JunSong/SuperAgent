package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.companymcp.CompanyMcpDtos;
import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.companymcp.CompanyMcpCall;
import com.superagent.core.companymcp.CompanyMcpCallPage;
import com.superagent.core.companymcp.CompanyMcpCallQuery;
import com.superagent.core.companymcp.CompanyMcpCallStore;
import com.superagent.core.companymcp.CompanyMcpCredentialStore;
import com.superagent.core.companymcp.CompanyMcpSystemTestStore;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpOperationStore;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.core.companymcp.CompanyMcpSystemStore;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an administrator does with the company's built-in MCP: define systems and their operations (tools), and read
 * the call log. Every change is validated, audited and takes effect at once.
 */
@Service
public class CompanyMcpAdminService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9_]{1,31}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_]+)\\}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> RISKS = Set.of(CompanyMcpOperation.RISK_READ, CompanyMcpOperation.RISK_WRITE,
            CompanyMcpOperation.RISK_DESTRUCTIVE);
    private static final Set<String> AUTH = Set.of(CompanyMcpSystem.AUTH_NONE, CompanyMcpSystem.AUTH_BEARER,
            CompanyMcpSystem.AUTH_API_KEY_HEADER, CompanyMcpSystem.AUTH_API_KEY_QUERY, CompanyMcpSystem.AUTH_BASIC,
            CompanyMcpSystem.AUTH_PERSONAL_TOKEN, CompanyMcpSystem.AUTH_SHARED_AND_PERSONAL,
            CompanyMcpSystem.AUTH_OAUTH);
    private static final Set<String> LOCATIONS = Set.of("path", "query", "header", "body");

    private final CompanyMcpSystemStore systems;
    private final CompanyMcpOperationStore operations;
    private final CompanyMcpCallStore calls;
    private SecretCipher cipher; // null in tests that store no credential
    private AuditRecorder audit; // null in tests
    private CompanyMcpCredentialStore credentials; // null in tests without personal credentials
    private CompanyMcpSystemTestStore tests; // null in tests

    public CompanyMcpAdminService(CompanyMcpSystemStore systems, CompanyMcpOperationStore operations,
                                  CompanyMcpCallStore calls) {
        this.systems = systems;
        this.operations = operations;
        this.calls = calls;
    }

    @Autowired(required = false)
    void setCipher(SecretCipher cipher) {
        this.cipher = cipher;
    }

    @Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    @Autowired(required = false)
    void setCredentials(CompanyMcpCredentialStore credentials) {
        this.credentials = credentials;
    }

    @Autowired(required = false)
    void setTests(CompanyMcpSystemTestStore tests) {
        this.tests = tests;
    }

    /** The latest connectivity test of each system, by system id. */
    public java.util.Map<String, CompanyMcpDtos.SystemTestResult> lastTests() {
        java.util.Map<String, CompanyMcpDtos.SystemTestResult> out = new java.util.HashMap<>();
        if (tests != null) {
            tests.list().forEach(t -> out.put(t.systemId(), new CompanyMcpDtos.SystemTestResult(t.ok(),
                    t.httpStatus(), t.message(), t.durationMs(), t.testedAt())));
        }
        return out;
    }

    // --- systems ---

    public List<CompanyMcpSystem> systems() {
        return systems.list();
    }

    public CompanyMcpSystem saveSystem(String id, CompanyMcpDtos.SystemInput in, String actor) {
        if (in == null) {
            throw new IllegalArgumentException("缺少系统内容");
        }
        String name = in.name() == null ? "" : in.name().strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("请填写系统名称");
        }
        if (name.length() > 200) {
            throw new IllegalArgumentException("系统名称太长（最多 200 个字符）");
        }
        String baseUrl = in.baseUrl() == null ? "" : in.baseUrl().strip();
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        String config = validatedConfig(in.configJson());
        if (baseUrl.isEmpty()) {
            throw new IllegalArgumentException("请填写系统地址");
        }
        String auth = in.authMethod() == null || in.authMethod().isBlank() ? CompanyMcpSystem.AUTH_NONE
                : in.authMethod().strip().toUpperCase(Locale.ROOT);
        if (!AUTH.contains(auth)) {
            throw new IllegalArgumentException("不支持的认证方式：" + in.authMethod());
        }
        String requestedType = blankToNull(in.type());
        if (requestedType != null) {
            String protocolForType = CompanyMcpProtocols.protocolOf(requestedType);
            config = CompanyMcpProtocols.withProtocol(config, protocolForType);
            if (CompanyMcpProtocols.SQL.equals(protocolForType)) {
                String t = requestedType.strip().toLowerCase(Locale.ROOT);
                String url = baseUrl.toLowerCase(Locale.ROOT);
                if (CompanyMcpProtocols.TYPE_MYSQL.equals(t) && !url.startsWith("jdbc:mysql:")) {
                    throw new IllegalArgumentException("MySQL 资源的地址需以 jdbc:mysql:// 开头");
                }
                if (CompanyMcpProtocols.TYPE_POSTGRESQL.equals(t) && !url.startsWith("jdbc:postgresql:")) {
                    throw new IllegalArgumentException("PostgreSQL 资源的地址需以 jdbc:postgresql:// 开头");
                }
            }
        }
        String protocol = validatedProtocol(config);
        validatedBaseUrl(protocol, baseUrl, auth, allowPrivate(config));
        CompanyMcpSystem current = id == null ? null
                : systems.find(id).orElseThrow(() -> new NotFoundException("系统不存在：" + id));
        Instant now = Instant.now();
        String systemId = id == null ? UUID.randomUUID().toString() : id;
        String resourceType = CompanyMcpProtocols.typeOf(protocol, baseUrl);
        // Default tools are generated for a new resource whose type the administrator picked (not for an older
        // address-based sql system saved without a type).
        boolean withDefaults = requestedType != null && (CompanyMcpProtocols.TYPE_MYSQL.equals(resourceType)
                || CompanyMcpProtocols.TYPE_POSTGRESQL.equals(resourceType)
                || CompanyMcpProtocols.TYPE_KAFKA.equals(resourceType));
        String slug = slugOf(config);
        List<CompanyMcpOperation> defaults = List.of();
        if (withDefaults) {
            if (slug.isEmpty() || !SLUG.matcher(slug).matches()) {
                throw new IllegalArgumentException("请填写资源标识：小写字母、数字、下划线，以字母开头（2–32 个字符），会用作工具名前缀，如 orders");
            }
            if (current == null) {
                defaults = defaultOperations(systemId, resourceType, slug, actor, now);
                for (CompanyMcpOperation op : defaults) {
                    if (operations.findByKey(op.key()).isPresent()) {
                        throw new IllegalArgumentException("工具名已被使用：" + op.key() + "，请换一个资源标识");
                    }
                }
            }
        }
        String credentialCipher = null;
        if (CompanyMcpSystem.AUTH_OAUTH.equals(auth)) {
            CompanyMcpOAuthApp oldApp = current != null && CompanyMcpSystem.AUTH_OAUTH.equals(current.authMethod())
                    ? CompanyMcpOAuthApp.of(current.configJson()) : null;
            CompanyMcpOAuthApp app = CompanyMcpOAuthApp.of(config);
            if (app == null || !app.usable()) {
                throw new IllegalArgumentException("请在设置的 oauth 里填写 authorizeUrl、tokenUrl 和 clientId");
            }
            requireHttpsUrl(app.authorizeUrl(), "OAuth 授权地址");
            requireHttpsUrl(app.tokenUrl(), "OAuth 令牌地址");
            boolean sameApp = oldApp != null && new CompanyMcpOAuthApp(app.authorizeUrl(), app.tokenUrl(),
                    app.clientId(), null, null).sameAppAs(oldApp);
            String secretCipher = null;
            if (in.credential() != null && !in.credential().isBlank()) {
                if (cipher == null) {
                    throw new IllegalStateException("没有可用的加密组件，无法保存凭据");
                }
                secretCipher = cipher.encrypt(in.credential().strip());
            } else if (sameApp) {
                secretCipher = oldApp.clientSecretCipher(); // left blank while editing: keep the stored secret
            }
            config = CompanyMcpOAuthApp.into(config, new CompanyMcpOAuthApp(app.authorizeUrl(), app.tokenUrl(),
                    app.clientId(), secretCipher, app.scopes()));
            if (oldApp != null && !sameApp && credentials != null) {
                credentials.deleteAll(systemId); // tokens from another OAuth app no longer apply
            }
        } else if (!CompanyMcpSystem.AUTH_NONE.equals(auth) && !CompanyMcpSystem.AUTH_PERSONAL_TOKEN.equals(auth)) {
            if (in.credential() != null && !in.credential().isBlank()) {
                if (cipher == null) {
                    throw new IllegalStateException("没有可用的加密组件，无法保存凭据");
                }
                credentialCipher = cipher.encrypt(in.credential().strip());
            } else if (current != null && auth.equals(current.authMethod()) && baseUrl.equals(current.baseUrl())) {
                credentialCipher = current.credentialCipher();
            }
            if (credentialCipher == null) {
                throw new IllegalArgumentException("请填写这个系统的凭据");
            }
        }
        boolean enabled = in.enabled() != null ? in.enabled() : (current != null && current.enabled());
        if (current != null && !auth.equals(current.authMethod()) && credentials != null) {
            credentials.deleteAll(systemId); // tokens made for another method no longer apply
        }
        CompanyMcpSystem saved = systems.save(new CompanyMcpSystem(systemId,
                name, blankToNull(in.description()), blankToNull(in.category()), baseUrl, auth, credentialCipher,
                config, enabled, current == null ? actor : current.createdBy(), actor,
                current == null ? now : current.createdAt(), now));
        for (CompanyMcpOperation op : defaults) {
            operations.save(op);
        }
        if (!defaults.isEmpty()) {
            record(actor, "company_mcp.system.default_tools", "company_mcp_system", saved.id(), saved.name(),
                    "type=" + resourceType + " slug=" + slug + " tools=" + defaults.size());
        }
        record(actor, current == null ? "company_mcp.system.create" : "company_mcp.system.update",
                "company_mcp_system", saved.id(), saved.name(), "baseUrl=" + baseUrl + " auth=" + auth
                        + (enabled ? "" : " disabled"));
        return saved;
    }

    /** The system's configuration as the admin page shows it: an OAuth client secret stays hidden. */
    public static String visibleConfig(CompanyMcpSystem s) {
        return CompanyMcpOAuthApp.withoutSecret(s.configJson());
    }

    /**
     * Asks a gRPC system's reflection service for its descriptors and stores them in {@code configJson.grpc.descriptor}
     * so its operations can be called. Returns the services the server exposes.
     */
    public CompanyMcpDtos.GrpcReflection reflectGrpc(String systemId, String service, String actor) {
        CompanyMcpSystem system = systems.find(systemId)
                .orElseThrow(() -> new NotFoundException("系统不存在：" + systemId));
        if (!CompanyMcpProtocols.GRPC.equals(CompanyMcpProtocols.of(system))) {
            throw new IllegalArgumentException("这个系统不是 gRPC 系统");
        }
        CompanyMcpGrpc.Reflection found;
        try {
            found = CompanyMcpGrpc.reflect(system, service);
        } catch (CompanyMcpGrpc.Failure e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        String config = system.configJson() == null || system.configJson().isBlank() ? "{}" : system.configJson();
        try {
            com.fasterxml.jackson.databind.node.ObjectNode root =
                    (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(config);
            com.fasterxml.jackson.databind.node.ObjectNode grpc = root.path("grpc").isObject()
                    ? (com.fasterxml.jackson.databind.node.ObjectNode) root.path("grpc") : root.putObject("grpc");
            grpc.put("descriptor", found.descriptorBase64());
            config = root.toString();
        } catch (IOException e) {
            throw new IllegalStateException("配置无法写入", e);
        }
        Instant now = Instant.now();
        systems.save(new CompanyMcpSystem(system.id(), system.name(), system.description(), system.category(),
                system.baseUrl(), system.authMethod(), system.credentialCipher(), config, system.enabled(),
                system.createdBy(), actor, system.createdAt(), now));
        record(actor, "company_mcp.system.grpc_reflect", "company_mcp_system", system.id(), system.name(),
                "services=" + found.services().size());
        return new CompanyMcpDtos.GrpcReflection(found.services(), found.descriptorBase64().length());
    }

    /** Deletes a system and its operations; the call log stays. */
    public void deleteSystem(String id, String actor) {
        CompanyMcpSystem s = systems.find(id).orElseThrow(() -> new NotFoundException("系统不存在：" + id));
        systems.delete(id);
        if (credentials != null) {
            credentials.deleteAll(id);
        }
        if (tests != null) {
            tests.delete(id);
        }
        record(actor, "company_mcp.system.delete", "company_mcp_system", id, s.name(), "baseUrl=" + s.baseUrl());
    }

    /** How many employees have connected their own token to this system. */
    public int connectedCount(String systemId) {
        return credentials == null ? 0 : credentials.list(systemId).size();
    }

    // --- operations ---

    public List<CompanyMcpOperation> operations(String systemId) {
        return systemId == null || systemId.isBlank() ? operations.list() : operations.ofSystem(systemId);
    }

    public CompanyMcpOperation operation(String id) {
        return operations.find(id).orElseThrow(() -> new NotFoundException("操作不存在：" + id));
    }

    public CompanyMcpOperation saveOperation(String id, String systemId, CompanyMcpDtos.OperationInput in,
                                             String actor) {
        if (in == null) {
            throw new IllegalArgumentException("缺少操作内容");
        }
        CompanyMcpOperation current = id == null ? null
                : operations.find(id).orElseThrow(() -> new NotFoundException("操作不存在：" + id));
        String sid = current != null ? current.systemId() : systemId;
        if (sid == null || sid.isBlank()) {
            throw new IllegalArgumentException("缺少所属系统");
        }
        CompanyMcpSystem system = systems.find(sid).orElseThrow(() -> new IllegalArgumentException("系统不存在：" + sid));
        String key = in.key() == null ? "" : in.key().strip();
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("工具名只能用小写字母、数字和下划线，以字母开头（2–64 个字符）");
        }
        operations.findByKey(key).filter(other -> !other.id().equals(id)).ifPresent(other -> {
            throw new IllegalArgumentException("工具名已被使用：" + key);
        });
        String name = in.name() == null || in.name().isBlank() ? key : in.name().strip();
        String protocol = CompanyMcpProtocols.of(system);
        String method = in.method() == null ? "" : in.method().strip().toUpperCase(Locale.ROOT);
        String path = in.path() == null ? "" : in.path().strip();
        if (CompanyMcpProtocols.GRPC.equals(protocol) && !"RPC".equals(method)) {
            throw new IllegalArgumentException("gRPC 系统的方法只能是 RPC");
        }
        if (CompanyMcpProtocols.SQL.equals(protocol) && !isSqlMethod(method)) {
            throw new IllegalArgumentException("数据库只读系统的方法只能是 SQL（或 SQL_QUERY / SQL_TABLES / SQL_DESCRIBE）");
        }
        if (CompanyMcpProtocols.KAFKA.equals(protocol) && !isKafkaMethod(method)) {
            throw new IllegalArgumentException("Kafka 资源的方法只能是 KAFKA_TOPICS / KAFKA_READ / KAFKA_PRODUCE");
        }
        if (CompanyMcpProtocols.HTTP.equals(protocol) && !METHODS.contains(method)) {
            throw new IllegalArgumentException("方法只能是 GET / POST / PUT / PATCH / DELETE");
        }
        String paramsSchema = validatedSchema(in.paramsSchema(), CompanyMcpProtocols.HTTP.equals(protocol) ? path : "");
        String responseConfig = validatedResponseConfig(in.responseConfig());
        String risk = in.risk() == null || in.risk().isBlank() ? CompanyMcpOperation.RISK_READ
                : in.risk().strip().toLowerCase(Locale.ROOT);
        if (!RISKS.contains(risk)) {
            throw new IllegalArgumentException("风险级别只能是 read / write / destructive");
        }
        validatedOperation(protocol, method, path, paramsSchema, risk);
        boolean enabled = in.enabled() != null ? in.enabled() : (current != null && current.enabled());
        Instant now = Instant.now();
        CompanyMcpOperation saved = operations.save(new CompanyMcpOperation(id == null ? UUID.randomUUID().toString()
                : id, system.id(), key, name, blankToNull(in.description()), method, path, paramsSchema,
                responseConfig, risk, enabled, current == null ? actor : current.createdBy(), actor,
                current == null ? now : current.createdAt(), now));
        record(actor, current == null ? "company_mcp.operation.create" : "company_mcp.operation.update",
                "company_mcp_operation", saved.id(), saved.key(), method + " " + path + " risk=" + risk
                        + (enabled ? "" : " disabled"));
        return saved;
    }

    private static boolean isSqlMethod(String method) {
        return CompanyMcpMethods.SQL.equals(method) || CompanyMcpMethods.SQL_QUERY.equals(method)
                || CompanyMcpMethods.SQL_TABLES.equals(method) || CompanyMcpMethods.SQL_DESCRIBE.equals(method);
    }

    private static boolean isKafkaMethod(String method) {
        return CompanyMcpMethods.KAFKA_TOPICS.equals(method) || CompanyMcpMethods.KAFKA_READ.equals(method)
                || CompanyMcpMethods.KAFKA_PRODUCE.equals(method);
    }

    private static String slugOf(String config) {
        JsonNode node = parseQuietly(config);
        return node == null ? "" : node.path("slug").asText("").strip();
    }

    /** The default tools a database or Kafka resource comes with (docs §17.2): one row per tool. */
    private List<CompanyMcpOperation> defaultOperations(String systemId, String type, String slug, String actor,
                                                        Instant now) {
        List<CompanyMcpOperation> out = new ArrayList<>();
        if (CompanyMcpProtocols.TYPE_KAFKA.equals(type)) {
            out.add(defaultOp(systemId, slug + "_topics", "列出 Topic", "列出这个 Kafka 里的 topic 名称。",
                    CompanyMcpMethods.KAFKA_TOPICS, "{\"type\":\"object\",\"properties\":{}}",
                    CompanyMcpOperation.RISK_READ, true, actor, now));
            out.add(defaultOp(systemId, slug + "_read", "读取消息",
                    "读取一个 topic 最近的若干条消息（或某个时间之后的消息），只读，不影响业务消费组。",
                    CompanyMcpMethods.KAFKA_READ,
                    "{\"type\":\"object\",\"properties\":{\"topic\":{\"type\":\"string\",\"description\":\"Topic 名称\"},"
                            + "\"maxMessages\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":200,\"description\":\"最多返回多少条，默认 20\"},"
                            + "\"since\":{\"type\":\"string\",\"description\":\"只看这个时间之后的消息，ISO 时间，如 2026-01-01T00:00:00Z（可选）\"}},"
                            + "\"required\":[\"topic\"]}",
                    CompanyMcpOperation.RISK_READ, true, actor, now));
            out.add(defaultOp(systemId, slug + "_produce", "发送消息",
                    "往这个 Kafka 的一个 topic 发送一条消息（写操作，调用前会请发起人确认）。",
                    CompanyMcpMethods.KAFKA_PRODUCE,
                    "{\"type\":\"object\",\"properties\":{\"topic\":{\"type\":\"string\",\"description\":\"Topic 名称\"},"
                            + "\"key\":{\"type\":\"string\",\"description\":\"消息 key（可选）\"},"
                            + "\"value\":{\"type\":\"string\",\"description\":\"消息内容\"}},\"required\":[\"topic\",\"value\"]}",
                    CompanyMcpOperation.RISK_WRITE, false, actor, now));
            return out;
        }
        out.add(defaultOp(systemId, slug + "_query", "只读查询",
                "在这个数据库上执行一条只读 SQL 查询，返回列名和行（受行数上限约束）。只在需要查询数据时使用，不要用来修改数据。",
                CompanyMcpMethods.SQL_QUERY,
                "{\"type\":\"object\",\"properties\":{\"sql\":{\"type\":\"string\",\"description\":\"单条只读 SQL（SELECT / WITH / SHOW / EXPLAIN / DESCRIBE），不要带分号或多条语句\"},"
                        + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":1000,\"description\":\"最多返回的行数（可选）\"}},\"required\":[\"sql\"]}",
                CompanyMcpOperation.RISK_READ, true, actor, now));
        out.add(defaultOp(systemId, slug + "_tables", "列出表",
                "列出这个数据库里的表和视图（名称和类型）。不确定有哪些表时先调用这个。",
                CompanyMcpMethods.SQL_TABLES, "{\"type\":\"object\",\"properties\":{}}",
                CompanyMcpOperation.RISK_READ, true, actor, now));
        out.add(defaultOp(systemId, slug + "_describe", "查看表结构",
                "查看一张表的列：列名、类型、是否可空。查询某张表前先看它的结构。",
                CompanyMcpMethods.SQL_DESCRIBE,
                "{\"type\":\"object\",\"properties\":{\"table\":{\"type\":\"string\",\"description\":\"表名（可写成 库名.表名）\"}},\"required\":[\"table\"]}",
                CompanyMcpOperation.RISK_READ, true, actor, now));
        return out;
    }

    private static CompanyMcpOperation defaultOp(String systemId, String key, String name, String description,
                                                 String method, String schema, String risk, boolean enabled,
                                                 String actor, Instant now) {
        return new CompanyMcpOperation(UUID.randomUUID().toString(), systemId, key, name, description, method, "",
                schema, null, risk, enabled, actor, actor, now, now);
    }

    public void deleteOperation(String id, String actor) {
        CompanyMcpOperation op = operation(id);
        operations.delete(id);
        record(actor, "company_mcp.operation.delete", "company_mcp_operation", id, op.key(), op.method() + " " + op.path());
    }

    // --- OpenAPI import ---

    /** Reads an OpenAPI / Swagger document (pasted or fetched) into candidate operations, marking names already used. */
    public CompanyMcpDtos.OpenApiPreview previewOpenApi(String systemId, String content, String url) {
        CompanyMcpSystem system = systems.find(systemId)
                .orElseThrow(() -> new NotFoundException("系统不存在：" + systemId));
        requireHttpSystem(system, "OpenAPI 导入");
        String text = content == null || content.isBlank()
                ? OpenApiImporter.fetch(url, allowPrivate(system.configJson())) : content;
        OpenApiImporter.Result result = OpenApiImporter.parse(text);
        List<CompanyMcpDtos.OpenApiOperation> ops = result.operations().stream()
                .map(c -> new CompanyMcpDtos.OpenApiOperation(c.key(), c.name(), c.description(), c.method(),
                        c.path(), c.paramsSchema(), c.risk(), operations.findByKey(c.key()).isPresent(), null))
                .toList();
        return new CompanyMcpDtos.OpenApiPreview(ops, result.warnings());
    }

    /** Reads one curl example into a candidate operation for this system (relative path, parameters, risk). */
    public CompanyMcpDtos.OpenApiPreview previewCurl(String systemId, String curl) {
        CompanyMcpSystem system = systems.find(systemId)
                .orElseThrow(() -> new NotFoundException("系统不存在：" + systemId));
        requireHttpSystem(system, "curl 导入");
        OpenApiImporter.Result result = CurlImporter.parse(curl, system.baseUrl());
        List<CompanyMcpDtos.OpenApiOperation> ops = result.operations().stream()
                .map(c -> new CompanyMcpDtos.OpenApiOperation(c.key(), c.name(), c.description(), c.method(),
                        c.path(), c.paramsSchema(), c.risk(), operations.findByKey(c.key()).isPresent(), null))
                .toList();
        return new CompanyMcpDtos.OpenApiPreview(ops, result.warnings());
    }

    /** Adds the chosen operations as tools of the system (new ones only, drafts unless asked to enable them). */
    public CompanyMcpDtos.OpenApiImportResult importOpenApi(String systemId, List<CompanyMcpDtos.OperationInput> ops,
                                                            String actor) {
        return importOpenApi(systemId, ops, false, actor);
    }

    /**
     * Adds the chosen operations to the system. A name that already exists is skipped — unless {@code overwrite},
     * which updates that tool in place (its enabled state and name are kept; only the imported fields change).
     */
    public CompanyMcpDtos.OpenApiImportResult importOpenApi(String systemId, List<CompanyMcpDtos.OperationInput> ops,
                                                            boolean overwrite, String actor) {
        systems.find(systemId).orElseThrow(() -> new NotFoundException("系统不存在：" + systemId));
        int imported = 0;
        int skipped = 0;
        Set<String> seen = new LinkedHashSet<>();
        for (CompanyMcpDtos.OperationInput in : ops == null ? List.<CompanyMcpDtos.OperationInput>of() : ops) {
            if (in == null || in.key() == null || in.key().isBlank()) {
                skipped++;
                continue;
            }
            String key = in.key().strip();
            if (!seen.add(key)) {
                skipped++;
                continue;
            }
            CompanyMcpOperation existing = operations.findByKey(key).orElse(null);
            if (existing != null) {
                if (!overwrite || !existing.systemId().equals(systemId)) {
                    skipped++;
                    continue;
                }
                CompanyMcpDtos.OperationInput merged = new CompanyMcpDtos.OperationInput(existing.key(),
                        in.name() == null ? existing.name() : in.name(), in.description(), in.method(), in.path(),
                        in.paramsSchema(), in.responseConfig(), in.risk(), existing.enabled());
                saveOperation(existing.id(), systemId, merged, actor);
                imported++;
                continue;
            }
            saveOperation(null, systemId, in, actor);
            imported++;
        }
        return new CompanyMcpDtos.OpenApiImportResult(imported, skipped);
    }

    // --- configuration document (YAML / JSON) ---

    private static final int CONFIG_VERSION = 1;

    private record ParsedOp(String key, String name, String description, String method, String path,
                            String paramsSchema, String responseConfig, String risk, boolean enabled) {
    }

    private record ParsedSystem(String name, String description, String category, String baseUrl, String authMethod,
                                String configJson, boolean enabled, List<ParsedOp> tools) {
    }

    /** Every system and its tools as one document for version control or another environment; never a credential. */
    public CompanyMcpDtos.ConfigDocument exportConfig(String format) {
        String fmt = format == null || format.isBlank() ? "yaml" : format.strip().toLowerCase(Locale.ROOT);
        if (!fmt.equals("yaml") && !fmt.equals("json")) {
            throw new IllegalArgumentException("导出格式只能是 yaml 或 json");
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("version", CONFIG_VERSION);
        List<Map<String, Object>> list = new ArrayList<>();
        for (CompanyMcpSystem s : systems.list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.name());
            if (s.description() != null) {
                m.put("description", s.description());
            }
            if (s.category() != null) {
                m.put("category", s.category());
            }
            m.put("baseUrl", s.baseUrl());
            m.put("authMethod", s.authMethod());
            m.put("credentialSet", s.credentialCipher() != null && !s.credentialCipher().isBlank());
            if (s.configJson() != null) {
                m.put("config", plain(CompanyMcpOAuthApp.withoutSecret(s.configJson())));
            }
            m.put("enabled", s.enabled());
            List<Map<String, Object>> tools = new ArrayList<>();
            for (CompanyMcpOperation o : operations.ofSystem(s.id())) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("key", o.key());
                t.put("name", o.name());
                if (o.description() != null) {
                    t.put("description", o.description());
                }
                t.put("method", o.method());
                t.put("path", o.path());
                if (o.paramsSchema() != null) {
                    t.put("paramsSchema", plain(o.paramsSchema()));
                }
                if (o.responseConfig() != null) {
                    t.put("responseConfig", plain(o.responseConfig()));
                }
                t.put("risk", o.risk());
                t.put("enabled", o.enabled());
                tools.add(t);
            }
            m.put("tools", tools);
            list.add(m);
        }
        doc.put("systems", list);
        String content;
        try {
            if (fmt.equals("json")) {
                content = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(doc);
            } else {
                DumperOptions options = new DumperOptions();
                options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
                options.setPrettyFlow(true);
                options.setWidth(120);
                options.setIndent(2);
                content = new Yaml(options).dump(doc);
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法导出配置：" + e.getMessage(), e);
        }
        return new CompanyMcpDtos.ConfigDocument(fmt, content);
    }

    private static Object plain(String json) {
        try {
            return JSON.convertValue(JSON.readTree(json), Object.class);
        } catch (Exception e) {
            return json;
        }
    }

    /** What importing this document would change; nothing is saved. */
    public CompanyMcpDtos.ConfigPreview previewConfig(String content) {
        List<String> warnings = new ArrayList<>();
        List<ParsedSystem> parsed = parseConfig(content, warnings);
        Map<String, CompanyMcpSystem> byName = new HashMap<>();
        systems.list().forEach(s -> byName.put(s.name(), s));
        Set<String> names = new HashSet<>();
        List<CompanyMcpDtos.ConfigSystemDiff> diffs = new ArrayList<>();
        for (ParsedSystem p : parsed) {
            if (!names.add(p.name())) {
                warnings.add("配置里有重名的系统 " + p.name() + "，只导入第一个");
                continue;
            }
            CompanyMcpSystem existing = byName.get(p.name());
            boolean same = existing != null && sameSystem(existing, p)
                    && java.util.Objects.equals(existing.configJson(), effectiveConfig(existing, p));
            String action = existing == null ? "create" : same ? "same" : "update";
            List<CompanyMcpDtos.ConfigOperationDiff> ops = new ArrayList<>();
            Set<String> keys = new HashSet<>();
            for (ParsedOp o : p.tools()) {
                if (!keys.add(o.key())) {
                    warnings.add("系统 " + p.name() + " 里工具名重复：" + o.key());
                    continue;
                }
                CompanyMcpOperation ex = operations.findByKey(o.key()).orElse(null);
                if (ex != null && (existing == null || !ex.systemId().equals(existing.id()))) {
                    warnings.add("工具名 " + o.key() + " 已被其他系统使用，将跳过");
                    continue;
                }
                String a = ex == null ? "create" : sameOperation(ex, o) ? "same" : "update";
                ops.add(new CompanyMcpDtos.ConfigOperationDiff(o.key(), a));
            }
            diffs.add(new CompanyMcpDtos.ConfigSystemDiff(p.name(), action, ops));
        }
        return new CompanyMcpDtos.ConfigPreview(CONFIG_VERSION, diffs, warnings);
    }

    /**
     * Applies a configuration document: new systems and tools are created (a new system needs its credential filled
     * in afterwards), existing ones are updated in place — their credentials and each tool's enabled switch stay as
     * they are. Nothing in the company that the document doesn't mention is touched.
     */
    public CompanyMcpDtos.ConfigImportResult importConfig(String content, String actor) {
        List<String> warnings = new ArrayList<>();
        List<ParsedSystem> parsed = parseConfig(content, warnings);
        Map<String, CompanyMcpSystem> byName = new HashMap<>();
        systems.list().forEach(s -> byName.put(s.name(), s));
        Set<String> names = new HashSet<>();
        int systemsCreated = 0;
        int systemsUpdated = 0;
        int operationsCreated = 0;
        int operationsUpdated = 0;
        Instant now = Instant.now();
        for (ParsedSystem p : parsed) {
            if (!names.add(p.name())) {
                warnings.add("配置里有重名的系统 " + p.name() + "，只导入第一个");
                continue;
            }
            CompanyMcpSystem existing = byName.get(p.name());
            String systemId;
            if (existing == null) {
                systemId = UUID.randomUUID().toString();
                systems.save(new CompanyMcpSystem(systemId, p.name(), p.description(), p.category(), p.baseUrl(),
                        p.authMethod(), null, p.configJson(), p.enabled(), actor, actor, now, now));
                systemsCreated++;
                if (needsCompanyCredential(p.authMethod())) {
                    warnings.add("系统 " + p.name() + " 需要填写公司凭据后才能调用");
                }
                if (CompanyMcpSystem.AUTH_OAUTH.equals(p.authMethod())) {
                    CompanyMcpOAuthApp app = CompanyMcpOAuthApp.of(p.configJson());
                    if (app == null || !app.usable()) {
                        warnings.add("系统 " + p.name() + " 需要配置 OAuth 应用（oauth）后才能让员工授权");
                    }
                }
            } else {
                systemId = existing.id();
                boolean methodChanged = !p.authMethod().equals(existing.authMethod());
                String configJson = effectiveConfig(existing, p);
                boolean appChanged = CompanyMcpSystem.AUTH_OAUTH.equals(p.authMethod())
                        && !sameOAuthApp(CompanyMcpOAuthApp.of(existing.configJson()),
                                CompanyMcpOAuthApp.of(configJson));
                if (methodChanged || appChanged) {
                    if (credentials != null) {
                        credentials.deleteAll(systemId); // tokens made for another method / app no longer apply
                    }
                }
                if (!sameSystem(existing, p) || !java.util.Objects.equals(existing.configJson(), configJson)) {
                    String credentialCipher = methodChanged ? null : existing.credentialCipher();
                    systems.save(new CompanyMcpSystem(systemId, p.name(), p.description(), p.category(), p.baseUrl(),
                            p.authMethod(), credentialCipher, configJson, p.enabled(),
                            existing.createdBy(), actor, existing.createdAt(), now));
                    systemsUpdated++;
                }
            }
            for (ParsedOp o : p.tools()) {
                CompanyMcpOperation ex = operations.findByKey(o.key()).orElse(null);
                if (ex != null && !ex.systemId().equals(systemId)) {
                    warnings.add("工具名 " + o.key() + " 已被其他系统使用，跳过");
                    continue;
                }
                if (ex == null) {
                    operations.save(new CompanyMcpOperation(UUID.randomUUID().toString(), systemId, o.key(), o.name(),
                            o.description(), o.method(), o.path(), o.paramsSchema(), o.responseConfig(), o.risk(),
                            o.enabled(), actor, actor, now, now));
                    operationsCreated++;
                } else if (!sameOperation(ex, o)) {
                    operations.save(new CompanyMcpOperation(ex.id(), systemId, o.key(), o.name(), o.description(),
                            o.method(), o.path(), o.paramsSchema(), o.responseConfig(), o.risk(), ex.enabled(),
                            ex.createdBy(), actor, ex.createdAt(), now));
                    operationsUpdated++;
                }
            }
        }
        record(actor, "company_mcp.config.import", "company_mcp", null, null,
                "systems+" + systemsCreated + "/~" + systemsUpdated + " tools+" + operationsCreated + "/~"
                        + operationsUpdated);
        return new CompanyMcpDtos.ConfigImportResult(systemsCreated, systemsUpdated, operationsCreated,
                operationsUpdated, warnings);
    }

    private static boolean needsCompanyCredential(String auth) {
        return !CompanyMcpSystem.AUTH_NONE.equals(auth) && !CompanyMcpSystem.AUTH_PERSONAL_TOKEN.equals(auth)
                && !CompanyMcpSystem.AUTH_OAUTH.equals(auth);
    }

    /**
     * The imported config with an OAuth app's stored client secret kept: an exported document never carries the
     * secret, so a re-import of the same app must not wipe it.
     */
    private static String effectiveConfig(CompanyMcpSystem existing, ParsedSystem p) {
        String configJson = p.configJson();
        if (!CompanyMcpSystem.AUTH_OAUTH.equals(p.authMethod())) {
            return configJson;
        }
        CompanyMcpOAuthApp oldApp = CompanyMcpOAuthApp.of(existing.configJson());
        CompanyMcpOAuthApp newApp = CompanyMcpOAuthApp.of(configJson);
        if (oldApp != null && newApp != null && newApp.clientSecretCipher() == null && sameOAuthApp(oldApp, newApp)) {
            return CompanyMcpOAuthApp.into(configJson, new CompanyMcpOAuthApp(newApp.authorizeUrl(),
                    newApp.tokenUrl(), newApp.clientId(), oldApp.clientSecretCipher(), newApp.scopes()));
        }
        return configJson;
    }

    /** Whether two OAuth apps are the same app: same authorize / token URLs and client id (the secret is not part). */
    private static boolean sameOAuthApp(CompanyMcpOAuthApp a, CompanyMcpOAuthApp b) {
        return a != null && b != null
                && new CompanyMcpOAuthApp(a.authorizeUrl(), a.tokenUrl(), a.clientId(), null, null).sameAppAs(b);
    }

    private static void requireHttpsUrl(String url, String label) {
        boolean ok;
        try {
            URI uri = new URI(url);
            ok = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            throw new IllegalArgumentException(label + "必须使用 https");
        }
    }

    /** Everything but the config, which callers compare with the effective (secret-preserving) config. */
    private static boolean sameSystem(CompanyMcpSystem s, ParsedSystem p) {
        return java.util.Objects.equals(s.description(), p.description())
                && java.util.Objects.equals(s.category(), p.category())
                && s.baseUrl().equals(p.baseUrl())
                && s.authMethod().equals(p.authMethod())
                && s.enabled() == p.enabled();
    }

    /** A tool's enabled switch is never changed by an import, so it is not part of what makes a tool differ. */
    private static boolean sameOperation(CompanyMcpOperation o, ParsedOp p) {
        return o.name().equals(p.name()) && java.util.Objects.equals(o.description(), p.description())
                && o.method().equals(p.method()) && o.path().equals(p.path())
                && java.util.Objects.equals(o.paramsSchema(), p.paramsSchema())
                && java.util.Objects.equals(o.responseConfig(), p.responseConfig())
                && o.risk().equals(p.risk());
    }

    private static List<ParsedSystem> parseConfig(String content, List<String> warnings) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("请粘贴配置内容（YAML 或 JSON）");
        }
        JsonNode root = OpenApiImporter.parseTree(content.strip());
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("配置必须是一个 YAML / JSON 对象");
        }
        int version = root.path("version").asInt(0);
        if (version != CONFIG_VERSION) {
            throw new IllegalArgumentException("不支持的配置版本：" + (version == 0 ? "缺少 version" : version));
        }
        JsonNode list = root.path("systems");
        if (!list.isArray()) {
            throw new IllegalArgumentException("配置里缺少 systems 列表");
        }
        List<ParsedSystem> out = new ArrayList<>();
        for (JsonNode sn : list) {
            if (!sn.isObject()) {
                throw new IllegalArgumentException("systems 里的每一项都必须是对象");
            }
            String name = text(sn, "name");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("系统缺少 name");
            }
            if (name.length() > 200) {
                throw new IllegalArgumentException("系统名称太长：" + name);
            }
            String baseUrl = text(sn, "baseUrl");
            if (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            String config = sn.has("config") && !sn.get("config").isNull() ? jsonOf(sn.get("config")) : null;
            config = validatedConfig(config);
            if (baseUrl.isEmpty()) {
                throw new IllegalArgumentException("系统 " + name + " 缺少 baseUrl");
            }
            String auth = text(sn, "authMethod").isEmpty() ? CompanyMcpSystem.AUTH_NONE
                    : text(sn, "authMethod").toUpperCase(Locale.ROOT);
            if (!AUTH.contains(auth)) {
                throw new IllegalArgumentException("系统 " + name + " 的认证方式不支持：" + auth);
            }
            String protocol = validatedProtocol(config);
            validatedBaseUrl(protocol, baseUrl, auth, allowPrivate(config));
            boolean enabled = sn.path("enabled").asBoolean(false);
            List<ParsedOp> tools = new ArrayList<>();
            JsonNode tn = sn.path("tools");
            if (tn.isArray()) {
                for (JsonNode t : tn) {
                    if (!t.isObject()) {
                        throw new IllegalArgumentException("系统 " + name + " 的 tools 里每一项都必须是对象");
                    }
                    String key = text(t, "key");
                    if (!KEY.matcher(key).matches()) {
                        throw new IllegalArgumentException("工具名不合法：" + key);
                    }
                    String toolName = text(t, "name").isEmpty() ? key : text(t, "name");
                    String method = text(t, "method").toUpperCase(Locale.ROOT);
                    if (CompanyMcpProtocols.HTTP.equals(protocol) && !METHODS.contains(method)) {
                        throw new IllegalArgumentException("工具 " + key + " 的方法不合法：" + method);
                    }
                    if (CompanyMcpProtocols.GRPC.equals(protocol) && !"RPC".equals(method)) {
                        throw new IllegalArgumentException("工具 " + key + " 的方法不合法（gRPC 只能是 RPC）：" + method);
                    }
                    if (CompanyMcpProtocols.SQL.equals(protocol) && !isSqlMethod(method)) {
                        throw new IllegalArgumentException("工具 " + key + " 的方法不合法（数据库只读只能是 SQL）：" + method);
                    }
                    if (CompanyMcpProtocols.KAFKA.equals(protocol) && !isKafkaMethod(method)) {
                        throw new IllegalArgumentException("工具 " + key + " 的方法不合法（Kafka 只能是 KAFKA_TOPICS / KAFKA_READ / KAFKA_PRODUCE）：" + method);
                    }
                    String path = text(t, "path");
                    String schema = validatedSchema(t.has("paramsSchema") && !t.get("paramsSchema").isNull()
                            ? jsonOf(t.get("paramsSchema")) : null,
                            CompanyMcpProtocols.HTTP.equals(protocol) ? path : "");
                    String response = validatedResponseConfig(t.has("responseConfig")
                            && !t.get("responseConfig").isNull() ? jsonOf(t.get("responseConfig")) : null);
                    String risk = text(t, "risk").isEmpty() ? CompanyMcpOperation.RISK_READ
                            : text(t, "risk").toLowerCase(Locale.ROOT);
                    if (!RISKS.contains(risk)) {
                        throw new IllegalArgumentException("工具 " + key + " 的风险级别不合法：" + risk);
                    }
                    try {
                        validatedOperation(protocol, method, path, schema, risk);
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("工具 " + key + "：" + e.getMessage());
                    }
                    tools.add(new ParsedOp(key, toolName, textOrNull(t, "description"), method, path, schema, response,
                            risk, t.path("enabled").asBoolean(false)));
                }
            } else if (!tn.isMissingNode() && !tn.isNull()) {
                throw new IllegalArgumentException("系统 " + name + " 的 tools 必须是列表");
            }
            out.add(new ParsedSystem(name, textOrNull(sn, "description"), textOrNull(sn, "category"), baseUrl, auth,
                    config, enabled, tools));
        }
        return out;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isTextual() || v.isNumber() ? v.asText("").strip() : "";
    }

    private static String textOrNull(JsonNode n, String field) {
        String v = text(n, field);
        return v.isEmpty() ? null : v;
    }

    private static String jsonOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        try {
            return JSON.writeValueAsString(node);
        } catch (IOException e) {
            throw new IllegalArgumentException("配置内容无法序列化：" + e.getMessage());
        }
    }

    // --- call log ---

    public List<CompanyMcpCall> calls(String systemId, String tool, String userId, String status, int limit) {
        return calls.list(systemId, tool, userId, status, limit <= 0 ? 100 : limit);
    }

    /** One page of the call log, newest first, narrowed by any filter and a time window. */
    public CompanyMcpCallPage queryCalls(CompanyMcpCallQuery q) {
        return calls.query(q);
    }

    // --- validation helpers ---

    private static String validatedConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String config = raw.strip();
        if (config.length() > 200_000) {
            throw new IllegalArgumentException("配置太长（最多 200000 个字符）");
        }
        JsonNode node;
        try {
            node = JSON.readTree(config);
        } catch (Exception e) {
            throw new IllegalArgumentException("配置不是合法的 JSON：" + e.getMessage());
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("配置必须是 JSON 对象");
        }
        return config;
    }

    /** Whether an internal or plain-http address is allowed for this system's configuration. */
    static boolean allowPrivate(String config) {
        if (config == null || config.isBlank()) {
            return false;
        }
        try {
            return JSON.readTree(config).path("allowPrivate").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    private static void requireHttpSystem(CompanyMcpSystem system, String action) {
        if (!CompanyMcpProtocols.HTTP.equals(CompanyMcpProtocols.of(system))) {
            throw new IllegalArgumentException(action + "只适用于 HTTP 系统");
        }
    }

    private static void validatedBaseUrl(String baseUrl) {
        URI uri;
        try {
            uri = new URI(baseUrl);
        } catch (Exception e) {
            throw new IllegalArgumentException("系统地址不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("grpc") || scheme.equals("grpcs")) {
            throw new IllegalArgumentException("gRPC 系统需要在配置里填写 grpc 对象（协议填 \"protocol\":\"grpc\" 或 \"grpc\":{}），地址用 grpc:// 或 grpcs://");
        }
        if (scheme.equals("jdbc")) {
            throw new IllegalArgumentException("数据库只读系统需要在配置里填写 database（或 \"protocol\":\"sql\"）");
        }
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("系统地址需以 http:// 或 https:// 开头");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("系统地址里没有主机名");
        }
    }

    private static String validatedProtocol(String config) {
        String protocol = CompanyMcpProtocols.of(config);
        if (!CompanyMcpProtocols.known(protocol)) {
            throw new IllegalArgumentException("protocol 只能是 http / grpc / sql / kafka：" + protocol);
        }
        if (CompanyMcpProtocols.GRPC.equals(protocol)) {
            JsonNode node = config == null ? null : parseQuietly(config);
            JsonNode grpc = node == null ? null : node.path("grpc");
            if (grpc == null || !grpc.isObject()) {
                throw new IllegalArgumentException("gRPC 系统需要在配置里填写 grpc 对象（descriptor 为 base64 FileDescriptorSet）");
            }
            String descriptor = grpc.path("descriptor").asText("");
            if (!descriptor.isBlank()) {
                try {
                    CompanyMcpGrpc.validateDescriptor(descriptor);
                } catch (CompanyMcpGrpc.Failure e) {
                    throw new IllegalArgumentException(e.getMessage());
                }
            }
        }
        return protocol;
    }

    private static JsonNode parseQuietly(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static void validatedBaseUrl(String protocol, String baseUrl, String auth, boolean allowPrivate) {
        if (CompanyMcpProtocols.GRPC.equals(protocol)) {
            URI uri;
            try {
                uri = new URI(baseUrl);
            } catch (Exception e) {
                throw new IllegalArgumentException("gRPC 地址不合法");
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("grpc") && !scheme.equals("grpcs")) {
                throw new IllegalArgumentException("gRPC 地址需以 grpc:// 或 grpcs:// 开头");
            }
            if (!allowPrivate && !scheme.equals("grpcs")) {
                throw new IllegalArgumentException("gRPC 地址必须使用 grpcs://（或在配置里设置 allowPrivate）");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("gRPC 地址里没有主机名");
            }
            if (uri.getPort() <= -1 || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IllegalArgumentException("gRPC 地址里的端口不合法");
            }
            return;
        }
        if (CompanyMcpProtocols.KAFKA.equals(protocol)) {
            try {
                CompanyMcpKafka.parseBrokers(baseUrl);
            } catch (CompanyMcpKafka.Failure e) {
                throw new IllegalArgumentException(e.getMessage());
            }
            if (!CompanyMcpSystem.AUTH_NONE.equals(auth) && !CompanyMcpSystem.AUTH_BASIC.equals(auth)) {
                throw new IllegalArgumentException("Kafka 资源只支持「不认证」或「SASL（用户名:密码）」认证");
            }
            return;
        }
        if (CompanyMcpProtocols.SQL.equals(protocol)) {
            try {
                CompanyMcpDatabase.checkUrl(baseUrl);
            } catch (CompanyMcpDatabase.Failure e) {
                throw new IllegalArgumentException(e.getMessage());
            }
            if (!CompanyMcpSystem.AUTH_NONE.equals(auth) && !CompanyMcpSystem.AUTH_BASIC.equals(auth)) {
                throw new IllegalArgumentException("数据库只读系统只支持「不认证」或「Basic（用户名:密码）」认证");
            }
            String lower = baseUrl.toLowerCase(Locale.ROOT);
            boolean local = !lower.contains("://");
            if (local && !allowPrivate) {
                throw new IllegalArgumentException("本地数据库地址需要在配置里设置 allowPrivate");
            }
            return;
        }
        validatedBaseUrl(baseUrl);
    }

    /** The method / target rules of one protocol for an operation: HTTP paths, gRPC "/Service/Method", SQL templates. */
    private static void validatedOperation(String protocol, String method, String path, String paramsSchema,
                                           String risk) {
        if (CompanyMcpProtocols.GRPC.equals(protocol)) {
            if (path.length() > 1000) {
                throw new IllegalArgumentException("gRPC 方法路径太长");
            }
            int slash = path.lastIndexOf('/');
            if (!path.startsWith("/") || slash <= 0 || slash == path.length() - 1
                    || path.chars().anyMatch(Character::isWhitespace)
                    || path.substring(1, slash).chars().anyMatch(c -> !(Character.isLetterOrDigit(c) || c == '.'
                    || c == '_')) || path.substring(slash + 1).chars().anyMatch(c -> !(Character.isLetterOrDigit(c)
                    || c == '_'))) {
                throw new IllegalArgumentException("gRPC 方法需写成 /包.Service/方法（如 /ticket.TicketService/Get）");
            }
            return;
        }
        if (CompanyMcpProtocols.KAFKA.equals(protocol)) {
            if (!isKafkaMethod(method)) {
                throw new IllegalArgumentException("Kafka 工具的方法只能是 KAFKA_TOPICS / KAFKA_READ / KAFKA_PRODUCE");
            }
            if (CompanyMcpMethods.KAFKA_PRODUCE.equals(method) && CompanyMcpOperation.RISK_READ.equals(risk)) {
                throw new IllegalArgumentException("发送消息的工具不能是 read 风险级别");
            }
            if (!CompanyMcpMethods.KAFKA_PRODUCE.equals(method) && !CompanyMcpOperation.RISK_READ.equals(risk)) {
                throw new IllegalArgumentException("这个 Kafka 工具只能是 read 风险级别");
            }
            return;
        }
        if (CompanyMcpProtocols.SQL.equals(protocol)) {
            if (!CompanyMcpOperation.RISK_READ.equals(risk)) {
                throw new IllegalArgumentException("数据库只读操作只能是 read 风险级别");
            }
            if (CompanyMcpMethods.SQL_QUERY.equals(method) || CompanyMcpMethods.SQL_TABLES.equals(method)
                    || CompanyMcpMethods.SQL_DESCRIBE.equals(method)) {
                return; // the default database tools: their parameters are fixed by the tool itself
            }
            if (!CompanyMcpMethods.SQL.equals(method)) {
                throw new IllegalArgumentException("数据库只读操作的方法只能是 SQL");
            }
            if (path.length() > 1000) {
                throw new IllegalArgumentException("SQL 模板太长（最多 1000 个字符）");
            }
            try {
                CompanyMcpDatabase.checkReadOnlyTemplate(path);
            } catch (CompanyMcpDatabase.Failure e) {
                throw new IllegalArgumentException("SQL 模板不合法：" + e.getMessage());
            }
            JsonNode props = parseQuietly(paramsSchema).path("properties");
            for (String name : CompanyMcpDatabase.paramNames(path)) {
                if (!props.has(name)) {
                    throw new IllegalArgumentException("SQL 参数未在参数定义中声明：" + name);
                }
            }
            return;
        }
        if (!path.startsWith("/") || path.contains("?") || path.contains("#") || path.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("路径需以 / 开头，不带查询串或空格（如 /tickets/{id}）");
        }
    }

    private static String validatedSchema(String raw, String path) {
        String value = raw == null || raw.isBlank() ? "{\"type\":\"object\",\"properties\":{}}" : raw.strip();
        JsonNode node;
        try {
            node = JSON.readTree(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数定义不是合法的 JSON：" + e.getMessage());
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("参数定义必须是 JSON Schema 对象");
        }
        JsonNode props = node.path("properties");
        if (!props.isMissingNode() && !props.isObject()) {
            throw new IllegalArgumentException("参数定义的 properties 必须是对象");
        }
        JsonNode locs = node.path("x-locations");
        if (!locs.isMissingNode()) {
            if (!locs.isObject()) {
                throw new IllegalArgumentException("x-locations 必须是对象（字段 → path / query / header / body）");
            }
            for (java.util.Iterator<JsonNode> it = locs.elements(); it.hasNext(); ) {
                String loc = it.next().asText("");
                if (!LOCATIONS.contains(loc)) {
                    throw new IllegalArgumentException("x-locations 只能填 path / query / header / body：" + loc);
                }
            }
        }
        // Every {placeholder} in the path must be a declared parameter.
        Matcher m = PLACEHOLDER.matcher(path);
        while (m.find()) {
            String p = m.group(1);
            if (!props.has(p)) {
                throw new IllegalArgumentException("路径参数未在参数定义中声明：" + p);
            }
            if (locs.isObject() && locs.has(p) && !"path".equals(locs.path(p).asText())) {
                throw new IllegalArgumentException("路径参数 " + p + " 的位置应为 path");
            }
        }
        return value;
    }

    private static String validatedResponseConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(raw.strip());
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("返回配置必须是 JSON 对象");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("返回配置不是合法的 JSON");
        }
        return raw.strip();
    }

    /** The path parameter names in a path template, in order. */
    static List<String> pathParams(String path) {
        List<String> out = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(path == null ? "" : path);
        while (m.find()) {
            if (!out.contains(m.group(1))) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    static Set<String> distinct(Iterable<String> values) {
        Set<String> out = new LinkedHashSet<>();
        values.forEach(out::add);
        return out;
    }

    private void record(String actor, String action, String type, String id, String name, String detail) {
        if (audit != null) {
            audit.record(actor == null ? AuditRecorder.SYSTEM : actor, action, type, id, name, detail);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
