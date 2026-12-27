package com.superagent.web.auth;

import com.superagent.permission.DefaultPolicy;
import com.superagent.permission.RelationResolver;
import com.superagent.permission.ResourceType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Set;

/**
 * The company's administration as permission resources (docs/superagent-permission.html §5.5): one area per part of
 * the admin API, read or written. The default is what the platform always did: administrators (and the owner) may,
 * nobody else. Rules — or the company's own permission system — can narrow it, never widen it: the role check in
 * {@code SecurityConfig} still applies first.
 */
@Configuration(proxyBeanMethods = false)
public class AdminAreas {

    public static final String TYPE = "admin_area";
    public static final String READ = "read";
    public static final String WRITE = "write";

    /** Areas outside {@code /api/v1/admin/}; those inside are named by their first path segment. */
    static final List<String> KNOWN = List.of("users", "org", "settings", "providers", "connectors", "workers",
            "api-keys", "api-tokens", "model-prices", "integrations", "file-storage", "cluster", "usage", "handover",
            "channels", "inbox", "company-mcp");

    @Bean
    ResourceType adminAreaResourceType() {
        return new ResourceType(TYPE, Set.of(READ, WRITE), Set.of(), RelationResolver.NONE,
                (subject, action, resource, relation, context) ->
                        subject.roles().contains("ADMIN")
                                ? DefaultPolicy.Outcome.ALLOW : DefaultPolicy.Outcome.DENY,
                KNOWN);
    }

    /**
     * The admin area a request falls in, or null when it isn't an admin request (or is one the engine must not gate).
     * Mirrors the admin-only matchers of {@code SecurityConfig}. The permission page itself is never gated by the
     * engine: a wrong rule or an unreachable company permission system must not lock administrators out of fixing it.
     */
    static String areaOf(String uri, String method) {
        if (uri == null || !uri.startsWith("/api/v1/")) {
            return null;
        }
        String rest = uri.substring("/api/v1/".length());
        String first = segment(rest, 0);
        return switch (first) {
            case "users", "org", "providers", "workers" -> first;
            case "settings" -> "/api/v1/settings".equals(uri) && "GET".equalsIgnoreCase(method) ? null : "settings";
            case "connectors" -> connectorsArea(uri, method);
            case "admin" -> {
                String area = segment(rest, 1);
                yield area.isEmpty() || "permission".equals(area) ? null : area;
            }
            default -> null;
        };
    }

    /** Everyone lists connectors, reads their tools and manages their own authorization; the rest is admin. */
    private static String connectorsArea(String uri, String method) {
        boolean get = "GET".equalsIgnoreCase(method);
        if (get && ("/api/v1/connectors".equals(uri) || uri.matches("/api/v1/connectors/[^/]+/tools"))) {
            return null;
        }
        if (uri.matches("/api/v1/connectors/[^/]+/(token|bind-code)")) {
            return null;
        }
        return "connectors";
    }

    private static String segment(String path, int index) {
        String[] parts = path.split("/");
        return index < parts.length ? parts[index] : "";
    }

    static String actionOf(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) ? READ : WRITE;
    }
}
