package com.superagent.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.knowledge.KnowledgeAuthMode;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeHit;
import com.superagent.core.knowledge.KnowledgeSearchQuery;
import com.superagent.core.net.EgressGuard;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Talks to an MCP knowledge base: handshake, tool discovery, and one search call. Connections are https-only, never
 * follow redirects, and re-check the endpoint against the egress guard. Results are normalised to {@link KnowledgeHit};
 * the fields MCP tools use differ, so the mapping reads common names and leaves missing ones empty.
 */
@Service
public class McpKnowledgeClient {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROTOCOL = "2025-06-18";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration TOOLS_FRESH = Duration.ofMinutes(10);
    private static final int MAX_BODY = 2 * 1024 * 1024;

    private final KnowledgeCredentialService credentials;
    private EgressGuard egress = EgressGuard.PUBLIC_ONLY; // tests point it at a local fake
    private final Map<String, CachedTools> cache = new ConcurrentHashMap<>();
    private KnowledgeMcpConnectors connectors; // null in tests without connectors

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConnectors(KnowledgeMcpConnectors connectors) {
        this.connectors = connectors;
    }

    public McpKnowledgeClient(KnowledgeCredentialService credentials) {
        this.credentials = credentials;
    }

    void setEgress(EgressGuard egress) {
        this.egress = egress;
    }

    /** The tools the server lists, refreshed; {@code owner} is whoever is asking, for a per-person base. */
    public List<JsonNode> listTools(KnowledgeBase base, String owner) throws IOException, InterruptedException {
        String connectorId = KnowledgeMcpConnectors.idOf(base.config());
        if (connectorId != null) {
            return requireConnectors().listTools(connectorId, owner);
        }
        Session session = connect(base, owner);
        return tools(session, base, true);
    }

    /** One search: discover the tool if needed, call it, map its result. */
    public List<KnowledgeHit> search(KnowledgeBase base, KnowledgeSearchQuery query)
            throws IOException, InterruptedException {
        String connectorId = KnowledgeMcpConnectors.idOf(base.config());
        if (connectorId != null) {
            return searchConnector(base, connectorId, query);
        }
        Session session = connect(base, query.owner());
        List<JsonNode> tools = tools(session, base, false);
        String name = pickTool(tools, configuredTool(base));
        if (name == null) {
            throw new IOException("这个 MCP 服务没有检索工具");
        }
        JsonNode tool = tools.stream().filter(t -> name.equals(t.path("name").asText())).findFirst()
                .orElseThrow(() -> new IOException("工具不在列表里：" + name));
        JsonNode result = callTool(session, name, arguments(tool, query));
        return normalize(base, result, query.limit());
    }

    /** A base over an MCP-list server: its tools and the search call run with the asker's own authorization. */
    private List<KnowledgeHit> searchConnector(KnowledgeBase base, String connectorId, KnowledgeSearchQuery query)
            throws IOException, InterruptedException {
        KnowledgeMcpConnectors server = requireConnectors();
        List<JsonNode> tools = server.listTools(connectorId, query.owner());
        String name = pickTool(tools, configuredTool(base));
        if (name == null) {
            throw new IOException("这个 MCP 服务没有检索工具");
        }
        JsonNode tool = tools.stream().filter(t -> name.equals(t.path("name").asText())).findFirst()
                .orElseThrow(() -> new IOException("工具不在列表里：" + name));
        return normalize(base, server.callTool(connectorId, query.owner(), name, arguments(tool, query)), query.limit());
    }

    private KnowledgeMcpConnectors requireConnectors() throws IOException {
        if (connectors == null) {
            throw new IOException("MCP 列表不可用");
        }
        return connectors;
    }

    /** The tool named in the base's config, if any. */
    public String configuredTool(KnowledgeBase base) {
        String tool = config(base.config()).path("tool").asText("");
        return tool.isBlank() ? null : tool;
    }

    /** A configured tool wins; otherwise a tool named search / knowledge_search, then anything with "search". */
    public static String pickTool(List<JsonNode> tools, String configured) {
        if (configured != null && !configured.isBlank()) {
            return tools.stream().anyMatch(t -> configured.equals(t.path("name").asText())) ? configured : null;
        }
        for (String preferred : List.of("search", "knowledge_search")) {
            if (tools.stream().anyMatch(t -> preferred.equals(t.path("name").asText()))) {
                return preferred;
            }
        }
        return tools.stream().map(t -> t.path("name").asText(""))
                .filter(n -> n.toLowerCase(Locale.ROOT).contains("search"))
                .findFirst().orElse(null);
    }

    // --- the conversation ---

    private record Session(HttpClient http, String endpoint, Map<String, String> headers, String id) {
    }

    private record CachedTools(List<JsonNode> tools, Instant at) {
    }

    private Session connect(KnowledgeBase base, String owner) throws IOException, InterruptedException {
        String endpoint = base.endpoint();
        if (endpoint == null || !endpoint.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IOException("MCP 地址必须是 https://");
        }
        egress.check(endpoint); // resolves every address; refuses loopback / private / link-local / metadata
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        Map<String, String> headers = headers(base, owner);
        ObjectNode init = JSON.createObjectNode();
        init.put("protocolVersion", PROTOCOL);
        init.putObject("capabilities");
        init.putObject("clientInfo").put("name", "superagent").put("version", "1");
        Answer answer = rpc(http, endpoint, headers, null, 1, "initialize", init);
        notify(http, endpoint, headers, answer.session(), "notifications/initialized");
        return new Session(http, endpoint, headers, answer.session());
    }

    private List<JsonNode> tools(Session session, KnowledgeBase base, boolean refresh)
            throws IOException, InterruptedException {
        CachedTools cached = cache.get(base.id());
        if (!refresh && cached != null && cached.at().plus(TOOLS_FRESH).isAfter(Instant.now())) {
            return cached.tools();
        }
        Answer answer = rpc(session.http(), session.endpoint(), session.headers(), session.id(), 2,
                "tools/list", JSON.createObjectNode());
        if (answer.body().has("error")) {
            throw new IOException("MCP 服务返回错误：" + answer.body().path("error").path("message").asText(""));
        }
        List<JsonNode> tools = toList(answer.body().path("result").path("tools"));
        cache.put(base.id(), new CachedTools(tools, Instant.now()));
        return tools;
    }

    private JsonNode callTool(Session session, String tool, JsonNode args) throws IOException, InterruptedException {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", tool);
        params.set("arguments", args);
        Answer answer = rpc(session.http(), session.endpoint(), session.headers(), session.id(), 3,
                "tools/call", params);
        if (answer.body().has("error")) {
            throw new IOException("MCP 服务返回错误：" + answer.body().path("error").path("message").asText(""));
        }
        return answer.body().path("result");
    }

    /** Maps the query onto the tool's own parameter names, so we do not guess "query" when it wants "q". */
    static JsonNode arguments(JsonNode tool, KnowledgeSearchQuery query) {
        JsonNode props = tool.path("inputSchema").path("properties");
        String queryParam = firstPresent(props, List.of("query", "q", "keyword", "text", "search"));
        if (queryParam == null) {
            for (JsonNode required : tool.path("inputSchema").path("required")) {
                String name = required.asText();
                if ("string".equals(props.path(name).path("type").asText())) {
                    queryParam = name;
                    break;
                }
            }
        }
        ObjectNode args = JSON.createObjectNode();
        args.put(queryParam == null ? "query" : queryParam, query.query());
        String limitParam = firstPresent(props, List.of("limit", "top_k", "topK", "k", "count", "size"));
        if (limitParam != null) {
            args.put(limitParam, query.limit());
        }
        return args;
    }

    private static String firstPresent(JsonNode props, List<String> names) {
        for (String name : names) {
            if (props.has(name)) {
                return name;
            }
        }
        return null;
    }

    // --- result normalisation ---

    static List<KnowledgeHit> normalize(KnowledgeBase base, JsonNode result, int limit) {
        JsonNode root = result.has("structuredContent") ? result.get("structuredContent") : fromText(result);
        List<JsonNode> items = items(root);
        if (items.isEmpty() && root != null && root.isObject()) {
            items = List.of(root);
        }
        List<KnowledgeHit> hits = new ArrayList<>();
        int index = 0;
        for (JsonNode item : items) {
            String snippet = text(item, "snippet", "text", "content", "description", "summary", "body");
            if (snippet == null) {
                snippet = item.isTextual() ? item.asText() : item.toString();
            }
            String url = text(item, "url", "link", "href");
            String ref = text(item, "ref", "id");
            if (ref == null) {
                ref = (url != null ? url : base.id() + ":" + index);
            }
            String title = text(item, "title", "name", "label");
            String locator = text(item, "locator", "section", "page");
            String type = text(item, "type", "kind");
            Instant updated = instant(item, "updated_at", "updatedAt", "date", "modified_at");
            double score = item.path("score").asDouble(1.0 / (60 + index));
            hits.add(new KnowledgeHit(base.id(), base.name(), type == null ? "document" : type, ref, title, locator,
                    trim(snippet, 2000), url, updated, score));
            if (++index >= limit) {
                break;
            }
        }
        return hits;
    }

    private static JsonNode fromText(JsonNode result) {
        List<String> texts = new ArrayList<>();
        for (JsonNode item : result.path("content")) {
            if ("text".equals(item.path("type").asText())) {
                texts.add(item.path("text").asText(""));
            }
        }
        String joined = String.join("\n", texts).strip();
        if (joined.isEmpty()) {
            return null;
        }
        try {
            return JSON.readTree(joined);
        } catch (IOException e) {
            ObjectNode single = JSON.createObjectNode();
            single.put("text", joined);
            return single;
        }
    }

    private static List<JsonNode> items(JsonNode root) {
        if (root == null) {
            return List.of();
        }
        if (root.isArray()) {
            return toList(root);
        }
        for (String key : List.of("results", "items", "hits", "data", "documents")) {
            JsonNode array = root.path(key);
            if (array.isArray()) {
                return toList(array);
            }
        }
        return List.of();
    }

    private static List<JsonNode> toList(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);
        return out;
    }

    private static String text(JsonNode item, String... keys) {
        for (String key : keys) {
            JsonNode value = item.path(key);
            if (value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
            if (value.isNumber()) {
                return value.asText();
            }
        }
        return null;
    }

    private static Instant instant(JsonNode item, String... keys) {
        for (String key : keys) {
            JsonNode value = item.path(key);
            if (value.isNumber()) {
                return Instant.ofEpochSecond(value.asLong());
            }
            if (value.isTextual()) {
                try {
                    return Instant.parse(value.asText());
                } catch (RuntimeException ignored) {
                    // not ISO; leave it empty rather than guessing
                }
            }
        }
        return null;
    }

    private static String trim(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // --- transport ---

    private record Answer(JsonNode body, String session) {
    }

    private Answer rpc(HttpClient http, String endpoint, Map<String, String> headers, String session, int id,
                       String method, JsonNode params) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = send(http, endpoint, headers, session, message(id, method, params));
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new McpAuthRequiredException("这个 MCP 知识库需要授权");
        }
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("MCP 地址返回了重定向（不允许）");
        }
        if (response.statusCode() >= 400) {
            throw new IOException("MCP 服务返回 HTTP " + response.statusCode());
        }
        String nextSession = response.headers().firstValue("Mcp-Session-Id").orElse(session);
        String type = response.headers().firstValue("content-type").orElse("");
        String text = new String(response.body().readNBytes(MAX_BODY), StandardCharsets.UTF_8);
        JsonNode body = type.contains("text/event-stream") ? firstSse(text, id) : JSON.readTree(text);
        return new Answer(body == null ? JSON.createObjectNode() : body, nextSession);
    }

    private void notify(HttpClient http, String endpoint, Map<String, String> headers, String session, String method)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = send(http, endpoint, headers, session, message(null, method, null));
        response.body().close();
        if (response.statusCode() >= 300) {
            throw new IOException("MCP 服务返回 HTTP " + response.statusCode());
        }
    }

    private HttpResponse<InputStream> send(HttpClient http, String endpoint, Map<String, String> headers,
                                           String session, JsonNode body)
            throws IOException, InterruptedException {
        // Re-checked on every request: a DNS answer can change between the handshake and a later call. Fails closed
        // when nothing resolves. (Pinning the resolved address for the connect is the next hardening step.)
        egress.check(endpoint);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(TIMEOUT)
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        headers.forEach(request::header);
        if (session != null) {
            request.header("Mcp-Session-Id", session);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static ObjectNode message(Integer id, String method, JsonNode params) {
        ObjectNode message = JSON.createObjectNode();
        message.put("jsonrpc", "2.0");
        if (id != null) {
            message.put("id", id);
        }
        message.put("method", method);
        if (params != null) {
            message.set("params", params);
        }
        return message;
    }

    private static JsonNode firstSse(String text, int id) throws IOException {
        StringBuilder data = new StringBuilder();
        for (String line : text.split("\\R")) {
            if (line.startsWith("data:")) {
                data.append(line.substring(5).strip());
            } else if (line.isEmpty() && data.length() > 0) {
                JsonNode message = JSON.readTree(data.toString());
                data.setLength(0);
                if (message.path("id").asInt(-1) == id) {
                    return message;
                }
            }
        }
        if (data.length() > 0) {
            JsonNode message = JSON.readTree(data.toString());
            if (message.path("id").asInt(-1) == id) {
                return message;
            }
        }
        throw new IOException("MCP 服务没有返回结果");
    }

    private static JsonNode config(String raw) {
        try {
            return raw == null || raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    /**
     * A base that asks for authorisation uses only this person's own credential; there is no shared-token fallback.
     * A public base may use what its configuration carries.
     */
    private Map<String, String> headers(KnowledgeBase base, String owner) throws McpAuthRequiredException {
        if (base.authMode() != KnowledgeAuthMode.NONE) {
            String token = credentials.credential(base, owner)
                    .orElseThrow(() -> new McpAuthRequiredException("这个 MCP 知识库需要授权"));
            return Map.of("Authorization", "Bearer " + token);
        }
        return headers(config(base.config()));
    }

    private static Map<String, String> headers(JsonNode config) {
        Map<String, String> headers = new LinkedHashMap<>();
        String token = config.path("token").asText("");
        if (!token.isBlank()) {
            headers.put("Authorization", "Bearer " + token);
        }
        JsonNode custom = config.path("headers");
        if (custom.isObject()) {
            custom.fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
        }
        return headers;
    }
}
