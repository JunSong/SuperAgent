package com.superagent.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.platform.connector.ConnectorService;
import com.superagent.runtime.mcp.McpClient;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * A knowledge base backed by an MCP server from the MCP list: it runs with the asking employee's own authorization
 * of that server (their token or OAuth login), never a shared one. The server's id lives in the base's config under
 * {@code connector}.
 */
@Component
public class KnowledgeMcpConnectors {

    private static final ObjectMapper JSON = new ObjectMapper();
    static final String KEY = "connector";
    private static final Duration STDIO_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);

    private final ConnectorService connectors;
    private final McpClient client;

    public KnowledgeMcpConnectors(ConnectorService connectors, McpClient client) {
        this.connectors = connectors;
        this.client = client;
    }

    /** The MCP-list server a base is backed by; null for an address-based base. */
    static String idOf(String config) {
        if (config == null || config.isBlank()) {
            return null;
        }
        try {
            String id = JSON.readTree(config).path(KEY).asText("");
            return id.isBlank() ? null : id;
        } catch (IOException e) {
            return null;
        }
    }

    /** {@code config} with the connector id set, or removed when {@code connectorId} is null (the rest kept). */
    static String withId(String config, String connectorId) {
        ObjectNode root;
        try {
            JsonNode node = config == null || config.isBlank() ? null : JSON.readTree(config);
            root = node != null && node.isObject() ? (ObjectNode) node : JSON.createObjectNode();
        } catch (IOException e) {
            throw new IllegalArgumentException("高级设置必须是 JSON 对象");
        }
        if (connectorId == null) {
            root.remove(KEY);
        } else {
            root.put(KEY, connectorId);
        }
        return root.toString();
    }

    /** Whether this MCP-list server may back a knowledge base: it takes each employee's own authorization. */
    boolean allowed(String connectorId) {
        return connectors.personalMcpServer(connectorId);
    }

    /** Whether {@code owner} has authorized the server and it is usable for them now. */
    boolean authorised(String connectorId, String owner) {
        return connectors.specFor(connectorId, owner).isPresent();
    }

    List<JsonNode> listTools(String connectorId, String owner) throws IOException {
        McpServerSpec spec = spec(connectorId, owner);
        return client.listTools(spec, spec.transport() == ConnectorTransport.STDIO ? STDIO_TIMEOUT : HTTP_TIMEOUT);
    }

    /** Calls one tool and hands back a result shaped like the remote one ({@code structuredContent}). */
    JsonNode callTool(String connectorId, String owner, String tool, JsonNode args) throws IOException {
        McpServerSpec spec = spec(connectorId, owner);
        McpClient.ToolCallResult result = client.callTool(spec, tool, args,
                spec.transport() == ConnectorTransport.STDIO ? STDIO_TIMEOUT : HTTP_TIMEOUT);
        ObjectNode wrapped = JSON.createObjectNode();
        JsonNode content = result.structuredContent();
        if (content != null) {
            wrapped.set("structuredContent", content);
            return wrapped;
        }
        String text = result.text() == null ? "" : result.text().strip();
        try {
            wrapped.set("structuredContent", JSON.readTree(text));
        } catch (IOException e) {
            ObjectNode single = JSON.createObjectNode();
            single.put("text", text);
            wrapped.set("structuredContent", single);
        }
        return wrapped;
    }

    private McpServerSpec spec(String connectorId, String owner) throws IOException {
        return connectors.specFor(connectorId, owner).orElseThrow(() -> new McpAuthRequiredException(
                "这个 MCP 服务需要先在「MCP 列表」页授权"));
    }
}
