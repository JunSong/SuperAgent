package com.superagent.platform.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.usage.TokenUsage;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * One question straight to a model's API, for the system's small decisions: a CLI run would carry its whole
 * system prompt and tool list (some 20K tokens) for a short answer. Only on a key of the company's own; a
 * subscription login, or a CLI with no plain API (CodeBuddy, MiniMax, Qoder), still goes through the CLI.
 */
final class ModelApi {

    record Answer(String text, TokenUsage usage) {}

    /** Long enough for a requirement's description or a memory summary; the questions asked here are short. */
    private static final int MAX_OUTPUT = 8192;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15)).build();

    /** Whether {@link #ask} can reach this CLI's models on {@code credential}. */
    static boolean reaches(String providerKey, RunCredential credential) {
        if (credential == null || credential.apiKey() == null || credential.apiKey().isBlank()) {
            return false;
        }
        return switch (providerKey) {
            case "claude", "codex", "gemini", "deepseek", "glm", "kimi", "qwen", "grok" -> true;
            default -> false;
        };
    }

    Answer ask(String providerKey, String model, String prompt, RunCredential credential, long timeoutSeconds)
            throws IOException, InterruptedException {
        Duration timeout = Duration.ofSeconds(Math.max(5, timeoutSeconds));
        if ("claude".equals(providerKey)) {
            return anthropic(ApiAccess.anthropic(credential).orElseThrow(), model, prompt, timeout);
        }
        if ("gemini".equals(providerKey)) {
            return gemini(credential, model, prompt, timeout);
        }
        ProviderCatalog.Entry entry = ProviderCatalog.find(providerKey).orElseThrow();
        ApiAccess access = ApiAccess.of(entry, credential).orElseThrow();
        if ("codex".equals(providerKey)) {
            return responses(access, model, prompt, timeout);
        }
        return ProviderCatalog.ANTHROPIC.equals(entry.access().protocol())
                ? anthropic(access, model, prompt, timeout) : chat(access, model, prompt, timeout);
    }

    private Answer anthropic(ApiAccess access, String model, String prompt, Duration timeout) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", MAX_OUTPUT);
        body.putArray("messages").addObject().put("role", "user").put("content", prompt);
        HttpRequest.Builder req = post(access.base() + "/v1/messages", body, timeout).header("anthropic-version", "2023-06-01");
        access.authorize(req);
        JsonNode root = send(access.base(), req);
        StringBuilder text = new StringBuilder();
        root.path("content").forEach(c -> {
            if ("text".equals(c.path("type").asText())) {
                text.append(c.path("text").asText());
            }
        });
        JsonNode u = root.path("usage");
        return new Answer(text.toString(), new TokenUsage(model, u.path("input_tokens").asLong(0),
                u.path("cache_read_input_tokens").asLong(0), u.path("cache_creation_input_tokens").asLong(0), 0,
                u.path("output_tokens").asLong(0), 0, null));
    }

    private Answer chat(ApiAccess access, String model, String prompt, Duration timeout) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.putArray("messages").addObject().put("role", "user").put("content", prompt);
        JsonNode root = send(access.base(), access.authorizeBearer(post(access.base() + "/chat/completions", body, timeout)));
        JsonNode u = root.path("usage");
        long cached = u.path("prompt_tokens_details").path("cached_tokens").asLong(0);
        return new Answer(root.path("choices").path(0).path("message").path("content").asText(""),
                new TokenUsage(model, Math.max(0, u.path("prompt_tokens").asLong(0) - cached), cached, 0, 0,
                        u.path("completion_tokens").asLong(0),
                        u.path("completion_tokens_details").path("reasoning_tokens").asLong(0), null));
    }

    private Answer responses(ApiAccess access, String model, String prompt, Duration timeout) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("input", prompt);
        JsonNode root = send(access.base(), access.authorizeBearer(post(access.base() + "/responses", body, timeout)));
        StringBuilder text = new StringBuilder();
        root.path("output").forEach(o -> o.path("content").forEach(c -> {
            if ("output_text".equals(c.path("type").asText())) {
                text.append(c.path("text").asText());
            }
        }));
        JsonNode u = root.path("usage");
        long cached = u.path("input_tokens_details").path("cached_tokens").asLong(0);
        return new Answer(text.toString(), new TokenUsage(model, Math.max(0, u.path("input_tokens").asLong(0) - cached),
                cached, 0, 0, u.path("output_tokens").asLong(0),
                u.path("output_tokens_details").path("reasoning_tokens").asLong(0), null));
    }

    private Answer gemini(RunCredential credential, String model, String prompt, Duration timeout) throws IOException, InterruptedException {
        String base = credential.baseUrl() == null || credential.baseUrl().isBlank() ? ProviderInferenceProbe.GEMINI_API
                : credential.baseUrl().strip().replaceAll("/+$", "");
        String id = model.startsWith("models/") ? model.substring("models/".length()) : model;
        ObjectNode body = mapper.createObjectNode();
        body.putArray("contents").addObject().putArray("parts").addObject().put("text", prompt);
        JsonNode root = send(base, post(base + "/v1beta/models/" + java.net.URLEncoder.encode(id, StandardCharsets.UTF_8)
                + ":generateContent", body, timeout).header("x-goog-api-key", credential.apiKey()));
        StringBuilder text = new StringBuilder();
        root.path("candidates").path(0).path("content").path("parts").forEach(p -> {
            if (!p.path("thought").asBoolean(false)) {
                text.append(p.path("text").asText(""));
            }
        });
        JsonNode u = root.path("usageMetadata");
        long cached = u.path("cachedContentTokenCount").asLong(0);
        return new Answer(text.toString(), new TokenUsage(model, Math.max(0, u.path("promptTokenCount").asLong(0) - cached),
                cached, 0, 0, u.path("candidatesTokenCount").asLong(0), u.path("thoughtsTokenCount").asLong(0), null));
    }

    private HttpRequest.Builder post(String url, ObjectNode body, Duration timeout) throws IOException {
        return HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
    }

    private JsonNode send(String base, HttpRequest.Builder req) throws IOException, InterruptedException {
        HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.net.http.HttpTimeoutException e) {
            throw new IOException("no answer from " + base + " in time", e);
        }
        if (resp.statusCode() != 200) {
            throw new IOException(ProviderInferenceProbe.cause(resp.statusCode(), resp.body()) + "（HTTP "
                    + resp.statusCode() + ProviderInferenceProbe.errorDetail(resp.body()) + "）");
        }
        return mapper.readTree(resp.body());
    }
}
