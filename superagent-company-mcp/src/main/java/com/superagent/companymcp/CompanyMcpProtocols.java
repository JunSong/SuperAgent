package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.companymcp.CompanyMcpSystem;

import java.io.IOException;
import java.util.Locale;

/**
 * Protocol of a company MCP system (docs/superagent-company-mcp.html §16.3, §17): {@code http} (default), {@code grpc},
 * {@code sql} (read-only database) or {@code kafka}. Chosen by {@code configJson.protocol}, inferred from the
 * {@code grpc} / {@code database} / {@code kafka} settings block, or (when nothing says) from the address.
 *
 * <p>Admins pick a resource <b>type</b> instead: http, grpc, mysql, postgresql, kafka. mysql and postgresql are both
 * protocol sql (the JDBC address says which); the type is derived for display and for the default tools.</p>
 */
public final class CompanyMcpProtocols {

    static final String HTTP = "http";
    static final String GRPC = "grpc";
    static final String SQL = "sql";
    static final String KAFKA = "kafka";

    static final String TYPE_HTTP = "http";
    static final String TYPE_GRPC = "grpc";
    static final String TYPE_MYSQL = "mysql";
    static final String TYPE_POSTGRESQL = "postgresql";
    static final String TYPE_KAFKA = "kafka";

    private static final ObjectMapper JSON = new ObjectMapper();

    private CompanyMcpProtocols() {
    }

    static String of(CompanyMcpSystem system) {
        if (system == null) {
            return HTTP;
        }
        String fromConfig = of(system.configJson());
        if (!HTTP.equals(fromConfig) || explicitProtocol(system.configJson())) {
            return fromConfig;
        }
        String url = system.baseUrl() == null ? "" : system.baseUrl().strip().toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:")) {
            return SQL;
        }
        if (url.startsWith("kafka://")) {
            return KAFKA;
        }
        if (url.startsWith("grpc://") || url.startsWith("grpcs://")) {
            return GRPC;
        }
        return HTTP;
    }

    static String of(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return HTTP;
        }
        try {
            JsonNode node = JSON.readTree(configJson);
            if (node == null || !node.isObject()) {
                return HTTP;
            }
            String explicit = node.path("protocol").asText("").strip().toLowerCase(Locale.ROOT);
            if (!explicit.isEmpty()) {
                if (TYPE_MYSQL.equals(explicit) || TYPE_POSTGRESQL.equals(explicit)) {
                    return SQL;
                }
                return explicit;
            }
            if (node.path("grpc").isObject()) {
                return GRPC;
            }
            if (node.path("database").isObject()) {
                return SQL;
            }
            if (node.path("kafka").isObject()) {
                return KAFKA;
            }
        } catch (Exception e) {
            // an unreadable config is refused when it is saved; here HTTP is the default
        }
        return HTTP;
    }

    static boolean explicitProtocol(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(configJson);
            return node != null && node.isObject() && !node.path("protocol").asText("").isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    static boolean known(String protocol) {
        return HTTP.equals(protocol) || GRPC.equals(protocol) || SQL.equals(protocol) || KAFKA.equals(protocol);
    }

    /** The protocol for a resource type an admin chose; unknown types are refused. */
    static String protocolOf(String type) {
        String t = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        return switch (t) {
            case HTTP -> HTTP;
            case GRPC -> GRPC;
            case TYPE_MYSQL, TYPE_POSTGRESQL, SQL -> SQL;
            case KAFKA -> KAFKA;
            default -> throw new IllegalArgumentException("不支持的资源类型：" + type);
        };
    }

    /** The resource type as the admin page names it: http, grpc, mysql, postgresql, kafka (sql for a bare H2). */
    public static String typeOf(CompanyMcpSystem system) {
        return typeOf(of(system), system == null ? null : system.baseUrl());
    }

    static String typeOf(String protocol, String baseUrl) {
        if (SQL.equals(protocol)) {
            String url = baseUrl == null ? "" : baseUrl.strip().toLowerCase(Locale.ROOT);
            if (url.startsWith("jdbc:mysql:")) {
                return TYPE_MYSQL;
            }
            if (url.startsWith("jdbc:postgresql:")) {
                return TYPE_POSTGRESQL;
            }
            return SQL; // H2 (tests) or a legacy bare JDBC address
        }
        return protocol;
    }

    /** {@code config} with {@code protocol} set (the rest kept). */
    static String withProtocol(String configJson, String protocol) {
        ObjectNode root;
        try {
            JsonNode node = configJson == null || configJson.isBlank() ? null : JSON.readTree(configJson);
            root = node != null && node.isObject() ? (ObjectNode) node : JSON.createObjectNode();
        } catch (IOException e) {
            throw new IllegalArgumentException("配置不是合法的 JSON：" + e.getMessage());
        }
        root.put("protocol", protocol);
        return root.toString();
    }
}
