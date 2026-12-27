package com.superagent.worker.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.error.ForbiddenException;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Restricts a run token to the protocol methods/paths it was issued for, and to the grant model (R08).
 */
public final class GatewayRoutePolicy {

    private static final Set<String> ANTHROPIC_PATHS = Set.of("/v1/messages", "/v1/messages/count_tokens");
    /** CodeBuddy's product chat protocol (OpenAI Chat Completions under {@code /v2}). */
    private static final Set<String> CODEBUDDY_PATHS = Set.of("/v2/chat/completions");
    /** MiniMax Code's Anthropic-compatible Messages API. */
    private static final Set<String> MINIMAX_PATHS = Set.of("/v1/messages", "/v1/messages/count_tokens");
    /** Qoder's Responses-style gateway API. */
    private static final Set<String> QODER_PATHS = Set.of("/api/v1/responses");
    /** Qoder's model catalogue: the CLI reads it through the same base URL before a run. */
    private static final Set<String> QODER_MODEL_LIST_PATHS = Set.of("/api/v3/model/list");
    /**
     * OpenAI-compatible bases often already end in {@code /v1} ({@code api.openai.com/v1}).
     * Accept both {@code /v1/...} (CLI appended full path) and {@code /chat/completions} style suffixes.
     */
    private static final Set<String> OPENAI_PATHS = Set.of(
            "/v1/chat/completions", "/v1/responses",
            "/chat/completions", "/responses");

    /**
     * Gemini's native API: the model is in the path, not the body
     * ({@code /v1beta/models/<model>:generateContent}, {@code :streamGenerateContent}, {@code :countTokens}).
     */
    private static final java.util.regex.Pattern GEMINI_PATH = java.util.regex.Pattern.compile(
            "^/v1beta/models/([^/:]+):(generateContent|streamGenerateContent|countTokens)$");

    private static final ObjectMapper JSON = new ObjectMapper();

    private GatewayRoutePolicy() {
    }

    public static String normalizeSuffix(String suffix) {
        if (suffix == null || suffix.isBlank() || "/".equals(suffix)) {
            return "";
        }
        String raw = suffix.startsWith("/") ? suffix : "/" + suffix;
        String decoded;
        try {
            decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new ForbiddenException("非法网关路径");
        }
        if (decoded.contains("..") || decoded.indexOf('\\') >= 0) {
            throw new ForbiddenException("非法网关路径");
        }
        // collapse duplicate slashes
        StringBuilder sb = new StringBuilder(decoded.length());
        char prev = 0;
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c == '/' && prev == '/') {
                continue;
            }
            sb.append(c);
            prev = c;
        }
        String n = sb.toString();
        if (n.length() > 1 && n.endsWith("/")) {
            n = n.substring(0, n.length() - 1);
        }
        return n;
    }

    /** The shape before allowed model sets: the grant's own model only. */
    public static void assertAllowed(String protocol, String method, String suffix, String grantModel, byte[] body) {
        assertAllowed(protocol, method, suffix, grantModel,
                grantModel == null || grantModel.isBlank() ? java.util.Set.of() : java.util.Set.of(grantModel), body);
    }

    public static void assertAllowed(String protocol, String method, String suffix, String grantModel,
                                     java.util.Set<String> allowedModels, byte[] body) {
        String path = normalizeSuffix(suffix);
        String m = method == null ? "POST" : method.toUpperCase(Locale.ROOT);
        // Qoder CLI reads its model catalogue before a run through the same base URL; that is a metadata GET.
        if (UpstreamProxy.PROTOCOL_QODER.equals(protocol) && "GET".equals(m) && QODER_MODEL_LIST_PATHS.contains(path)) {
            return;
        }
        if (!"POST".equals(m)) {
            throw new ForbiddenException("受管网关仅允许 POST");
        }
        if (UpstreamProxy.PROTOCOL_ANTHROPIC.equals(protocol)) {
            if (!ANTHROPIC_PATHS.contains(path)) {
                throw new ForbiddenException("未授权的 Anthropic 路径: " + path);
            }
        } else if (UpstreamProxy.PROTOCOL_OPENAI.equals(protocol)) {
            if (!OPENAI_PATHS.contains(path)) {
                throw new ForbiddenException("未授权的 OpenAI 路径: " + path);
            }
        } else if (UpstreamProxy.PROTOCOL_GEMINI.equals(protocol)) {
            if (!GEMINI_PATH.matcher(path).matches()) {
                throw new ForbiddenException("未授权的 Gemini 路径: " + path);
            }
        } else if (UpstreamProxy.PROTOCOL_CODEBUDDY.equals(protocol)) {
            if (!CODEBUDDY_PATHS.contains(path)) {
                throw new ForbiddenException("未授权的 CodeBuddy 路径: " + path);
            }
        } else if (UpstreamProxy.PROTOCOL_MINIMAX.equals(protocol)) {
            if (!MINIMAX_PATHS.contains(path)) {
                throw new ForbiddenException("未授权的 MiniMax 路径: " + path);
            }
        } else if (UpstreamProxy.PROTOCOL_QODER.equals(protocol)) {
            if (!QODER_PATHS.contains(path)) {
                throw new ForbiddenException("未授权的 Qoder 路径: " + path);
            }
        } else {
            throw new ForbiddenException("unknown protocol");
        }
        boolean any = allowedModels != null && !allowedModels.isEmpty();
        if (any || (grantModel != null && !grantModel.isBlank())) {
            String reqModel = UpstreamProxy.PROTOCOL_GEMINI.equals(protocol) ? geminiModel(path) : requestModel(body);
            if (reqModel == null || reqModel.isBlank()) {
                throw new ForbiddenException("请求没有指定模型"); // the token's set can't be checked without one
            }
            java.util.Set<String> allowed = any ? allowedModels : java.util.Set.of(grantModel.strip());
            boolean ok = false;
            for (String allowedModel : allowed) {
                if (allowedModel != null && !allowedModel.isBlank()
                        && modelMatches(allowedModel.strip(), reqModel.strip())) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                throw new ForbiddenException("请求模型不在运行令牌允许的集合里");
            }
        }
    }

    /** The model named in a Gemini path, URL-decoded; null when the path isn't one. */
    static String geminiModel(String path) {
        java.util.regex.Matcher m = GEMINI_PATH.matcher(path == null ? "" : path);
        if (!m.matches()) {
            return null;
        }
        try {
            return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return m.group(1);
        }
    }

    static String requestModel(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            JsonNode n = JSON.readTree(body).get("model");
            return n != null && n.isTextual() ? n.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * CLIs and relays rewrite model names (vendor prefix, alias to full id), so exact equality is too strict: accept the same
     * name ignoring case, a vendor-prefixed one ({@code vendor/grant}), or a short alias ({@code opus}) that is a whole
     * dash/dot/colon-separated part of the request's last path segment ({@code claude-opus-4}).
     * Claude Code also fires helper calls on a small Anthropic model (often Haiku) under a Sonnet/Opus grant — those stay
     * allowed as the same Anthropic family; a different vendor stays refused.
     */
    static boolean modelMatches(String grant, String req) {
        if (grant.equalsIgnoreCase(req)) {
            return true;
        }
        String g = grant.toLowerCase(Locale.ROOT);
        String r = req.toLowerCase(Locale.ROOT);
        if (r.endsWith("/" + g)) {
            return true;
        }
        if (g.indexOf('/') < 0) {
            String last = r.substring(r.lastIndexOf('/') + 1);
            for (String part : last.split("[-_.:@\\s]+")) {
                if (part.equals(g)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Grant and request are both Claude / Anthropic short-alias models (helper Haiku under a Sonnet grant). */
    static boolean sameAnthropicFamily(String grantLower, String reqLower) {
        return anthropicFamily(grantLower) && anthropicFamily(reqLower);
    }

    static boolean anthropicFamily(String modelLower) {
        String last = modelLower.substring(modelLower.lastIndexOf('/') + 1);
        if (last.equals("opus") || last.equals("sonnet") || last.equals("haiku") || last.equals("claude")) {
            return true;
        }
        // claude-sonnet-4 / claude.haiku — not a glued token like "claudeopus"
        return last.startsWith("claude-") || last.startsWith("claude.");
    }
}
