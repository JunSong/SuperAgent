package com.superagent.platform.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.integration.IntegrationTestResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Checks an office suite's credentials against the provider (a token request): the entered values win, a blank
 * secret stands for the stored one, and nothing is saved. Only the four suites have a check.
 */
@Service
public class IntegrationTester {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final IntegrationService integrations;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String feishuBase;
    private final String larkBase;
    private final String dingtalkApi;
    private final String wecomBase;
    private final String slackApi;

    public IntegrationTester(IntegrationService integrations,
                             @Value("${superagent.feishu.base-url:https://open.feishu.cn}") String feishuBase,
                             @Value("${superagent.feishu.lark-base-url:https://open.larksuite.com}") String larkBase,
                             @Value("${superagent.dingtalk.api-url:https://api.dingtalk.com}") String dingtalkApi,
                             @Value("${superagent.wecom.base-url:https://qyapi.weixin.qq.com}") String wecomBase,
                             @Value("${superagent.slack.api-url:https://slack.com/api}") String slackApi) {
        this.integrations = integrations;
        this.feishuBase = feishuBase;
        this.larkBase = larkBase;
        this.dingtalkApi = dingtalkApi;
        this.wecomBase = wecomBase;
        this.slackApi = slackApi;
    }

    public IntegrationTestResult test(String key, Map<String, String> values) {
        Map<String, String> v = integrations.effectiveValues(key, values);
        try {
            return switch (key) {
                case IntegrationService.FEISHU -> feishu(v);
                case IntegrationService.DINGTALK -> dingtalk(v);
                case IntegrationService.WECOM -> wecom(v);
                case IntegrationService.SLACK -> slack(v);
                default -> new IntegrationTestResult(false, "这个集成不支持测试连接");
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new IntegrationTestResult(false, "测试被中断");
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new IntegrationTestResult(false, reason);
        }
    }

    private IntegrationTestResult feishu(Map<String, String> v) throws Exception {
        String appId = required(v, "appId", "App ID");
        String appSecret = required(v, "appSecret", "App Secret");
        String base = IntegrationService.FEISHU_DOMAIN_LARK.equals(v.get("domain")) ? larkBase : feishuBase;
        JsonNode r = post(base + "/open-apis/auth/v3/tenant_access_token/internal",
                JSON.createObjectNode().put("app_id", appId).put("app_secret", appSecret).toString(), null);
        return r.path("code").asInt(-1) == 0
                ? new IntegrationTestResult(true, null)
                : new IntegrationTestResult(false, "飞书：" + r.path("msg").asText("code " + r.path("code").asText()));
    }

    private IntegrationTestResult dingtalk(Map<String, String> v) throws Exception {
        String appKey = required(v, "clientId", "Client ID");
        String appSecret = required(v, "clientSecret", "Client Secret");
        JsonNode r = post(dingtalkApi + "/v1.0/oauth2/accessToken",
                JSON.createObjectNode().put("appKey", appKey).put("appSecret", appSecret).toString(), null);
        return !r.path("accessToken").asText("").isBlank()
                ? new IntegrationTestResult(true, null)
                : new IntegrationTestResult(false, "钉钉：" + r.path("message").asText("code " + r.path("code").asText()));
    }

    private IntegrationTestResult wecom(Map<String, String> v) throws Exception {
        String corpId = required(v, "corpId", "企业 ID");
        String secret = required(v, "secret", "应用 Secret");
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(wecomBase + "/cgi-bin/gettoken?corpid="
                                + enc(corpId) + "&corpsecret=" + enc(secret)))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode r = JSON.readTree(resp.body() == null ? "{}" : resp.body());
        return r.path("errcode").asInt(-1) == 0 && !r.path("access_token").asText("").isBlank()
                ? new IntegrationTestResult(true, null)
                : new IntegrationTestResult(false, "企业微信：" + r.path("errmsg").asText("errcode " + r.path("errcode").asText()));
    }

    private IntegrationTestResult slack(Map<String, String> v) throws Exception {
        String token = required(v, "botToken", "Bot Token");
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(slackApi + "/auth.test"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode r = JSON.readTree(resp.body() == null ? "{}" : resp.body());
        return r.path("ok").asBoolean(false)
                ? new IntegrationTestResult(true, null)
                : new IntegrationTestResult(false, "Slack：" + r.path("error").asText("HTTP " + resp.statusCode()));
    }

    private JsonNode post(String url, String body, String authorization) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode r = JSON.readTree(resp.body() == null || resp.body().isBlank() ? "{}" : resp.body());
        if (resp.statusCode() >= 500) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        return r;
    }

    private static String required(Map<String, String> v, String field, String label) {
        String value = v.get(field);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("请先填写 " + label);
        }
        return value;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
