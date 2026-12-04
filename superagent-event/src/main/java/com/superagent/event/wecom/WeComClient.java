package com.superagent.event.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.error.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The two calls a WeCom app needs: an access token (cached) and one application message to one employee. */
@Component
class WeComClient {

    private static final Logger log = LoggerFactory.getLogger(WeComClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Cached(String token, Instant until) {
    }

    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Cached> tokens = new ConcurrentHashMap<>();

    WeComClient(@Value("${superagent.wecom.base-url:https://qyapi.weixin.qq.com}") String baseUrl) {
        this.baseUrl = baseUrl;
    }

    String token(String corpId, String secret) throws IOException, InterruptedException {
        String key = corpId + "\u0000" + secret;
        Cached cached = tokens.get(key);
        if (cached != null && Instant.now().isBefore(cached.until())) {
            return cached.token();
        }
        URI uri = URI.create(baseUrl + "/cgi-bin/gettoken?corpid=" + enc(corpId) + "&corpsecret=" + enc(secret));
        JsonNode answer = get(uri);
        String token = answer.path("access_token").asText(null);
        if (token == null || token.isBlank()) {
            throw new IOException("企业微信 gettoken 失败：" + answer.path("errmsg").asText(""));
        }
        long ttl = Math.max(60, answer.path("expires_in").asLong(7200) - 120); // refreshed before it runs out
        tokens.put(key, new Cached(token, Instant.now().plusSeconds(ttl)));
        return token;
    }

    /** One application message to one employee; a failure is logged, never thrown into the message flow. */
    void send(String corpId, String secret, String agentId, String userId, String text) {
        try {
            String token = token(corpId, secret);
            String body = JSON.createObjectNode()
                    .put("touser", userId)
                    .put("msgtype", "text")
                    .put("agentid", Long.parseLong(agentId == null ? "0" : agentId.strip()))
                    .set("text", JSON.createObjectNode().put("content", text))
                    .toString();
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/cgi-bin/message/send?access_token=" + enc(token)))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            JsonNode answer = JSON.readTree(http.send(req, HttpResponse.BodyHandlers.ofString()).body());
            if (answer.path("errcode").asInt(0) != 0) {
                log.warn("wecom send failed: {} {}", answer.path("errcode").asInt(), answer.path("errmsg").asText());
            }
        } catch (NumberFormatException e) {
            log.warn("wecom send failed: AgentId 不是数字：{}", agentId);
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("wecom send failed: {}", e.getMessage());
        }
    }

    private JsonNode get(URI uri) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("企业微信返回 HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
