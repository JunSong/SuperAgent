package com.superagent.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Managed gateway round-trips.
 * <ul>
 *   <li>Always-on: HTTP protocol ITs (no real CLI binary).</li>
 *   <li>Gated: set {@code SUPERAGENT_GATEWAY_CLI_E2E=1} to run real binaries.
 *       When the gate is on and a required binary is missing, the test <em>fails</em>
 *       (does not silently skip).</li>
 * </ul>
 * Evidence logs go under {@code target/} (gitignored).
 */
class ManagedCliBinaryGatewayE2ETest {

    private static final String COMPANY_KEY = "sk-company-e2e-never-in-cli";
    private static final String GATE = "SUPERAGENT_GATEWAY_CLI_E2E";
    private static final Path RUNTIME_BIN = resolveRuntimeBin();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
    private final List<String> vendorAuths = new CopyOnWriteArrayList<>();
    private final AtomicInteger vendorHits = new AtomicInteger();
    private final AtomicReference<String> vendorBody = new AtomicReference<>();
    private final List<String> vendorBodies = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> firstToolName = new AtomicReference<>();
    private final AtomicReference<String> firstToolArgsJson = new AtomicReference<>("{}");
    private final AtomicInteger anthropicTurns = new AtomicInteger();

    private HttpServer vendor;
    private HttpServer gateway;
    private String vendorBase;
    private String gatewayBase;
    private ModelRunGrants grants;
    private UpstreamProxy proxy;
    private UsageRecorder recorder;

    private static Path resolveRuntimeBin() {
        Path fromModule = Path.of("..", "superagent-server", "data", "runtime", "node", "current", "bin")
                .toAbsolutePath().normalize();
        if (Files.isDirectory(fromModule)) {
            return fromModule;
        }
        return Path.of("superagent-server", "data", "runtime", "node", "current", "bin")
                .toAbsolutePath().normalize();
    }

    private static boolean gateOn() {
        return "1".equals(System.getenv(GATE));
    }

    private static void requireBinary(String name) {
        Path bin = RUNTIME_BIN.resolve(name);
        if (!Files.isExecutable(bin)) {
            fail(GATE + "=1 but executable missing: " + bin
                    + " (install into project runtime node, or unset " + GATE + ")");
        }
    }

    @BeforeEach
    void start() throws IOException {
        vendorHits.set(0);
        anthropicTurns.set(0);
        vendorAuths.clear();
        vendorBodies.clear();
        vendorBody.set(null);
        firstToolName.set(null);
        firstToolArgsJson.set("{}");

        vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vendor.setExecutor(Executors.newCachedThreadPool());
        vendor.createContext("/anthropic/v1/messages", this::anthropicMessages);
        vendor.createContext("/openai/v1/chat/completions", this::openaiChat);
        vendor.createContext("/openai/chat/completions", this::openaiChat);
        vendor.createContext("/openai/v1/responses", this::openaiResponses);
        vendor.createContext("/openai/responses", this::openaiResponses);
        vendor.start();
        vendorBase = "http://127.0.0.1:" + vendor.getAddress().getPort();

        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek"))).thenReturn(new CredentialService.Choice(
                new RunCredential("k-ds", vendorBase + "/anthropic", COMPANY_KEY, false)));
        when(credentials.current(eq("codex"))).thenReturn(new CredentialService.Choice(
                new RunCredential("k-cx", vendorBase + "/openai", COMPANY_KEY, false)));
        when(credentials.current(eq("claude"))).thenReturn(new CredentialService.Choice(
                new RunCredential("k-cl", vendorBase + "/anthropic", COMPANY_KEY, false)));
        when(credentials.current(eq("kimi"))).thenReturn(new CredentialService.Choice(
                new RunCredential("k-km", vendorBase + "/openai", COMPANY_KEY, false)));

        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.setExecutor(Executors.newCachedThreadPool());
        // Explicit prefix + root: some clients hit paths that the default root context mishandles.
        gateway.createContext("/api/v1/gateway/model", this::gatewayForward);
        gateway.createContext("/", this::gatewayForward);
        gateway.start();
        gatewayBase = "http://127.0.0.1:" + gateway.getAddress().getPort();

        grants = new ModelRunGrants(Set.of("deepseek", "codex", "grok", "claude", "glm", "kimi", "qwen"),
                gatewayBase, clock);
        recorder = mock(UsageRecorder.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<UsageRecorder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(recorder);
        proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);
        proxy.setGrants(grants);
        proxy.setShadowUsage(new GatewayShadowUsage(provider));
    }

    @AfterEach
    void stop() {
        if (gateway != null) {
            gateway.stop(0);
        }
        if (vendor != null) {
            vendor.stop(0);
        }
    }

    // ── always-on gateway protocol ITs (not CLI E2E) ─────────────────────────

    @Test
    void openAiResponsesGatewayForwardUsesCompanyKeyNotRunToken() throws Exception {
        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-cx", "alice", "codex", "gpt-5", Duration.ofMinutes(5)));
        String url = lease.gatewayBaseUrl() + "/v1/responses";
        HttpResponse<String> resp = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + lease.token())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"gpt-5\",\"input\":\"ping\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/gateway-e2e-openai-forward.log"),
                "status=" + resp.statusCode() + "\n" + resp.body());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(vendorHits.get()).isGreaterThan(0);
        assertThat(vendorAuths).anyMatch(a -> a != null && a.contains(COMPANY_KEY));
        assertThat(vendorAuths).noneMatch(a -> a != null && a.contains(lease.token()));
        ArgumentCaptor<UsageContext> ctx = ArgumentCaptor.forClass(UsageContext.class);
        verify(recorder, atLeastOnce()).record(ctx.capture(), any(String.class));
        assertThat(ctx.getValue().source()).isEqualTo(UsageContext.SOURCE_GATEWAY);
        grants.revoke(lease.token());
        assertThat(grants.find(lease.token()).orElseThrow().usable(clock.instant())).isFalse();
    }

    @Test
    void anthropicGatewayRejectsCompanyKeyAsBearerAndAcceptsRunToken() throws Exception {
        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-a", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        String url = lease.gatewayBaseUrl() + "/v1/messages";
        String body = "{\"model\":\"deepseek-chat\",\"max_tokens\":8,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> bad = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + COMPANY_KEY)
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(bad.statusCode()).isEqualTo(401);

        HttpResponse<String> ok = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + lease.token())
                .header("x-api-key", lease.token())
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(vendorAuths).anyMatch(a -> a != null && a.contains(COMPANY_KEY));
        verify(recorder, atLeastOnce()).record(any(UsageContext.class), any(String.class));
    }

    /**
     * CI-safe proof of {@link GatewayRoutePolicy#modelMatches} Anthropic-family helper allow /
     * cross-vendor deny. Does not depend on a real Claude binary (unlike the gated E2E, which
     * also pins helper env to the grant model and therefore never exercises this branch).
     */
    @Test
    void anthropicHelperHaikuUnderSonnetGrantIsForwardedCrossVendorIsRejected() throws Exception {
        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-helper", "alice", "claude", "claude-sonnet-4", Duration.ofMinutes(5)));
        String url = lease.gatewayBaseUrl() + "/v1/messages";
        HttpClient client = HttpClient.newHttpClient();

        int hitsBefore = vendorHits.get();
        HttpResponse<String> helper = client.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + lease.token())
                .header("x-api-key", lease.token())
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"claude-haiku-4-5\",\"max_tokens\":8,"
                                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(helper.statusCode()).as("helper haiku body=%s", helper.body()).isEqualTo(200);
        assertThat(vendorHits.get()).isGreaterThan(hitsBefore);
        assertThat(vendorAuths).anyMatch(a -> a != null && a.contains(COMPANY_KEY));
        assertThat(vendorAuths).noneMatch(a -> a != null && a.contains(lease.token()));

        int hitsAfterHelper = vendorHits.get();
        HttpResponse<String> otherVendor = client.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + lease.token())
                .header("x-api-key", lease.token())
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"deepseek-chat\",\"max_tokens\":8,"
                                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        // ForbiddenException is mapped to 502 by this test's gatewayForward handler.
        assertThat(otherVendor.statusCode()).isEqualTo(502);
        assertThat(otherVendor.body()).contains("请求模型与运行令牌不一致");
        assertThat(vendorHits.get()).as("cross-vendor must not reach upstream").isEqualTo(hitsAfterHelper);

        grants.revoke(lease.token());
    }

    // ── gated real-binary CLI E2E ────────────────────────────────────────────

    @Test
    void deepseekRealBinaryManagedRoundTripThroughGateway() throws Exception {
        Assumptions.assumeTrue(gateOn(), "set " + GATE + "=1 to run real CLI E2E");
        requireBinary("dsh");

        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-dsh", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        assertThat(lease.gatewayBaseUrl()).startsWith(gatewayBase + "/api/v1/gateway/model/anthropic");

        Path work = Files.createTempDirectory("sa-dsh-e2e-");
        Path envLog = work.resolve("env.log");
        Path wrapper = work.resolve("dsh-wrap.sh");
        Files.writeString(wrapper, "#!/bin/sh\n"
                + "printf 'DEEPSEEK_API_KEY=%s\\n' \"${DEEPSEEK_API_KEY-}\" > '" + envLog + "'\n"
                + "printf 'DEEPSEEK_BASE_URL=%s\\n' \"${DEEPSEEK_BASE_URL-}\" >> '" + envLog + "'\n"
                + "exec '" + RUNTIME_BIN.resolve("dsh") + "' \"$@\"\n");
        wrapper.toFile().setExecutable(true);

        // danger-full-access: workspace-write needs a host sandbox backend (sandbox-exec /
        // bubblewrap). Nested/CI sandboxes often lack one and yield SANDBOX_UNAVAILABLE on bash.
        List<String> cmd = List.of(
                wrapper.toString(),
                "--profile", "headless",
                "--json",
                "--permission-mode", "danger-full-access",
                "--approval-policy", "never",
                "-");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("DEEPSEEK_API_KEY", lease.token());
        pb.environment().put("DEEPSEEK_BASE_URL", lease.gatewayBaseUrl());
        pb.environment().put("ANTHROPIC_API_KEY", COMPANY_KEY);
        Process process = pb.start();
        try (OutputStream in = process.getOutputStream()) {
            in.write("Use the bash tool once to echo pong, then stop.\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        Files.createDirectories(Path.of("target"));
        String bodyPreview = vendorBody.get();
        if (bodyPreview != null && bodyPreview.length() > 2000) {
            bodyPreview = bodyPreview.substring(0, 2000) + "…(truncated)";
        }
        boolean anyToolResultUpstream = vendorBodies.stream()
                .anyMatch(b -> b.contains("tool_result") || b.contains("tool_use_id"));
        Files.writeString(Path.of("target/gateway-e2e-deepseek.log"),
                "exit=" + (finished ? process.exitValue() : "timeout")
                        + "\nvendorHits=" + vendorHits.get()
                        + "\nanthropicTurns=" + anthropicTurns.get()
                        + "\nfirstTool=" + firstToolName.get()
                        + "\nanyToolResultUpstream=" + anyToolResultUpstream
                        + "\nfirstBodyPreview=" + bodyPreview
                        + "\n" + stdout);

        assertThat(Files.readString(envLog)).contains("DEEPSEEK_API_KEY=" + lease.token())
                .contains("DEEPSEEK_BASE_URL=" + lease.gatewayBaseUrl())
                .doesNotContain(COMPANY_KEY);
        assertThat(String.join(" ", cmd)).doesNotContain(COMPANY_KEY).doesNotContain(lease.token());

        assertThat(finished).as("dsh finished: %s", stdout).isTrue();
        assertThat(process.exitValue()).as("dsh exit\n%s", stdout).isZero();
        assertThat(stdout).doesNotContain("\"kind\":\"error\"");
        assertThat(vendorAuths).isNotEmpty().allMatch(a -> a != null && a.contains(COMPANY_KEY));
        assertThat(vendorAuths).noneMatch(a -> a != null && a.contains(lease.token()));
        verify(recorder, atLeastOnce()).record(any(UsageContext.class), any(String.class));

        String tool = firstToolName.get();
        assertThat(tool).as("CLI must advertise at least one tool\n%s", stdout).isNotBlank();
        assertThat(stdout).contains("\"tool\":\"" + tool + "\"");
        assertThat(stdout).contains("\"tool_result\"").contains("\"status\":\"completed\"")
                .doesNotContain("\"status\":\"error\"");
        assertThat(anyToolResultUpstream).as("follow-up upstream must carry tool_result\n%s", stdout).isTrue();
        assertThat(anthropicTurns.get()).as("tool callback needs ≥2 anthropic turns\n%s", stdout)
                .isGreaterThanOrEqualTo(2);

        grants.revoke(lease.token());
        assertThat(grants.find(lease.token()).orElseThrow().usable(clock.instant())).isFalse();
    }

    @Test
    void claudeRealBinaryManagedRoundTripThroughGateway() throws Exception {
        Assumptions.assumeTrue(gateOn(), "set " + GATE + "=1 to run real CLI E2E");
        requireBinary("claude");

        // Non-blank grant model: exercises modelMatches (incl. Claude Code helper Haiku under this grant).
        String grantModel = "claude-sonnet-4";
        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-claude", "alice", "claude", grantModel, Duration.ofMinutes(5)));
        Path work = Files.createTempDirectory("sa-claude-e2e-");
        Path envLog = work.resolve("env.log");
        Path wrapper = work.resolve("claude-wrap.sh");
        Files.writeString(wrapper, "#!/bin/sh\n"
                + "printf 'ANTHROPIC_AUTH_TOKEN=%s\\n' \"${ANTHROPIC_AUTH_TOKEN-}\" > '" + envLog + "'\n"
                + "printf 'ANTHROPIC_API_KEY=%s\\n' \"${ANTHROPIC_API_KEY-}\" >> '" + envLog + "'\n"
                + "printf 'ANTHROPIC_BASE_URL=%s\\n' \"${ANTHROPIC_BASE_URL-}\" >> '" + envLog + "'\n"
                + "printf 'ANTHROPIC_SMALL_FAST_MODEL=%s\\n' \"${ANTHROPIC_SMALL_FAST_MODEL-}\" >> '" + envLog + "'\n"
                + "exec '" + RUNTIME_BIN.resolve("claude") + "' \"$@\" < /dev/null\n");
        wrapper.toFile().setExecutable(true);

        List<String> cmd = List.of(
                wrapper.toString(),
                "-p", "Reply with exactly the word pong and nothing else.",
                "--model", grantModel,
                "--output-format", "stream-json",
                "--verbose",
                "--dangerously-skip-permissions");
        // Pin helper models the same way ClaudeCliAgentRunner does for managed runs.
        // (This E2E drives the binary directly, not through the runner.)
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("ANTHROPIC_API_KEY", COMPANY_KEY);
        pb.environment().remove("ANTHROPIC_API_KEY");
        pb.environment().put("ANTHROPIC_AUTH_TOKEN", lease.token());
        pb.environment().put("ANTHROPIC_BASE_URL", lease.gatewayBaseUrl());
        pb.environment().put("ANTHROPIC_SMALL_FAST_MODEL", grantModel);
        pb.environment().put("ANTHROPIC_DEFAULT_HAIKU_MODEL", grantModel);

        Process process = pb.start();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/gateway-e2e-claude.log"),
                "exit=" + (finished ? process.exitValue() : "timeout")
                        + "\nvendorHits=" + vendorHits.get()
                        + "\n" + stdout);

        assertThat(Files.readString(envLog))
                .contains("ANTHROPIC_AUTH_TOKEN=" + lease.token())
                .contains("ANTHROPIC_BASE_URL=" + lease.gatewayBaseUrl())
                .contains("ANTHROPIC_SMALL_FAST_MODEL=" + grantModel)
                .doesNotContain(COMPANY_KEY);
        assertThat(finished).as("claude finished: %s", stdout).isTrue();
        assertThat(process.exitValue()).as("claude exit\n%s", stdout).isZero();
        assertThat(vendorHits.get()).isGreaterThan(0);
        assertThat(vendorAuths).isNotEmpty().allMatch(a -> a != null && a.contains(COMPANY_KEY));
        assertThat(vendorAuths).noneMatch(a -> a != null && a.contains(lease.token()));
        verify(recorder, atLeastOnce()).record(any(UsageContext.class), any(String.class));
        grants.revoke(lease.token());
        assertThat(grants.find(lease.token()).orElseThrow().usable(clock.instant())).isFalse();
    }

    @Test
    void kimiRealBinaryManagedRoundTripThroughGateway() throws Exception {
        Assumptions.assumeTrue(gateOn(), "set " + GATE + "=1 to run real CLI E2E");
        requireBinary("kimi");

        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-kimi", "alice", "kimi", "kimi-k2", Duration.ofMinutes(5)));
        Path work = Files.createTempDirectory("sa-kimi-e2e-");
        Path home = work.resolve("kimi-home");
        Files.createDirectories(home);
        String cfg = "default_model = \"superagent/kimi-k2\"\n\n"
                + "[providers.\"superagent\"]\ntype = \"kimi\"\n"
                + "base_url = " + jsonString(lease.gatewayBaseUrl()) + "\n"
                + "api_key = " + jsonString(lease.token()) + "\n\n"
                + "[models.\"superagent/kimi-k2\"]\nprovider = \"superagent\"\n"
                + "model = \"kimi-k2\"\nmax_context_size = 262144\n";
        Files.writeString(home.resolve("config.toml"), cfg);

        List<String> cmd = List.of(
                RUNTIME_BIN.resolve("kimi").toString(),
                "-p", "Reply with exactly the word pong and nothing else.",
                "--output-format", "stream-json");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("KIMI_CODE_HOME", home.toString());
        pb.environment().put("KIMI_API_KEY", COMPANY_KEY); // must not win over config.toml

        Process process = pb.start();
        process.getOutputStream().close();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/gateway-e2e-kimi.log"),
                "exit=" + (finished ? process.exitValue() : "timeout")
                        + "\nvendorHits=" + vendorHits.get()
                        + "\ncfgHasToken=" + cfg.contains(lease.token())
                        + "\ncfgHasCompany=" + cfg.contains(COMPANY_KEY)
                        + "\n" + stdout);

        assertThat(cfg).contains(lease.token()).doesNotContain(COMPANY_KEY);
        assertThat(finished).as("kimi finished: %s", stdout).isTrue();
        assertThat(process.exitValue()).as("kimi exit\n%s", stdout).isZero();
        assertThat(vendorHits.get()).isGreaterThan(0);
        assertThat(vendorAuths).isNotEmpty().allMatch(a -> a != null && a.contains(COMPANY_KEY));
        assertThat(vendorAuths).noneMatch(a -> a != null && a.contains(lease.token()));
        verify(recorder, atLeastOnce()).record(any(UsageContext.class), any(String.class));
        grants.revoke(lease.token());
        assertThat(grants.find(lease.token()).orElseThrow().usable(clock.instant())).isFalse();
    }

    /**
     * Credential-injection check only — <strong>not</strong> a managed round-trip.
     * Codex 0.17+ opens a WebSocket to {@code /responses}; the gateway currently allows POST only
     * ({@code ForbiddenException: 受管网关仅允许 POST}). HTTP Responses forward is covered by
     * {@link #openAiResponsesGatewayForwardUsesCompanyKeyNotRunToken}. Codex stays out of the
     * default managed-clis list until WebSocket upgrade is supported.
     */
    @Test
    void codexManagedCredentialLaunchKeepsCompanyKeyOutOfProcess() throws Exception {
        Assumptions.assumeTrue(gateOn(), "set " + GATE + "=1 to run real CLI E2E");
        requireBinary("codex");

        ModelRunLease lease = TenantContext.call("co-e2e",
                () -> grants.issue("t", "run-codex", "alice", "codex", "", Duration.ofMinutes(5)));
        Path work = Files.createTempDirectory("sa-codex-e2e-");
        Path envLog = work.resolve("env.log");
        Path argvLog = work.resolve("argv.log");
        Path wrapper = work.resolve("codex-wrap.sh");
        Files.writeString(wrapper, "#!/bin/sh\n"
                + "printf 'CODEX_API_KEY=%s\\n' \"${CODEX_API_KEY-}\" > '" + envLog + "'\n"
                + "printf 'OPENAI_API_KEY=%s\\n' \"${OPENAI_API_KEY-}\" >> '" + envLog + "'\n"
                + "printf '%s\\n' \"$*\" > '" + argvLog + "'\n"
                + "exec '" + RUNTIME_BIN.resolve("codex") + "' \"$@\"\n");
        wrapper.toFile().setExecutable(true);

        List<String> cmd = List.of(
                wrapper.toString(),
                "exec", "--json", "--skip-git-repo-check",
                "--dangerously-bypass-approvals-and-sandbox",
                "-c", "model_provider=\"openai\"",
                "-c", "openai_base_url=" + jsonString(lease.gatewayBaseUrl()),
                "-");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("OPENAI_API_KEY", "sk-host-must-not-win");
        pb.environment().put("CODEX_API_KEY", COMPANY_KEY);
        pb.environment().remove("OPENAI_API_KEY");
        pb.environment().remove("CODEX_API_KEY");
        pb.environment().put("CODEX_API_KEY", lease.token());

        Process process = pb.start();
        try (OutputStream in = process.getOutputStream()) {
            in.write("Reply with exactly: pong\n".getBytes(StandardCharsets.UTF_8));
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        int exit = finished ? process.exitValue() : -1;
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/gateway-e2e-codex.log"),
                "exit=" + (finished ? exit : "timeout")
                        + "\nvendorHits=" + vendorHits.get()
                        + "\nnote=credential-injection-only; WebSocket /responses not supported by gateway\n"
                        + stdout);

        String envDump = Files.readString(envLog);
        assertThat(envDump).contains("CODEX_API_KEY=" + lease.token())
                .doesNotContain(COMPANY_KEY)
                .doesNotContain("sk-host-must-not-win");
        assertThat(Files.readString(argvLog))
                .contains("openai_base_url=")
                .contains(lease.gatewayBaseUrl())
                .doesNotContain(COMPANY_KEY)
                .doesNotContain(lease.token());
        assertThat(finished).as("codex process ended: %s", stdout).isTrue();
        // Honest: turn failure is expected until the gateway speaks WebSocket Responses.
        assertThat(exit).as("codex managed round-trip is not claimed; exit may be non-zero\n%s", stdout)
                .isNotZero();
        assertThat(stdout).as("expected protocol failure evidence\n%s", stdout)
                .satisfiesAnyOf(
                        s -> assertThat(s).contains("turn.failed"),
                        s -> assertThat(s).contains("受管网关仅允许 POST"),
                        s -> assertThat(s).containsIgnoringCase("websocket"),
                        s -> assertThat(s).contains("502"));
        grants.revoke(lease.token());
        assertThat(grants.find(lease.token()).orElseThrow().usable(clock.instant())).isFalse();
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void gatewayForward(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String marker = "/api/v1/gateway/model/";
        int i = path.indexOf(marker);
        if (i < 0) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        String rest = path.substring(i + marker.length());
        int slash = rest.indexOf('/');
        String protocol = slash < 0 ? rest : rest.substring(0, slash);
        String suffix = slash < 0 ? "" : rest.substring(slash);
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null || auth.isBlank()) {
            auth = exchange.getRequestHeaders().getFirst("x-api-key");
            if (auth != null && !auth.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                auth = "Bearer " + auth;
            }
        }
        ModelRunGrant grant;
        try {
            grant = grants.require(auth);
        } catch (ModelRunGrants.UnauthorizedGatewayException e) {
            byte[] err = ("{\"error\":\"" + e.getMessage() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }
        byte[] body = exchange.getRequestBody().readAllBytes();
        Map<String, String> headers = Map.of(
                "content-type", "application/json",
                "anthropic-version", "2023-06-01");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AtomicInteger status = new AtomicInteger(200);
        try {
            int code = proxy.forward(grant, protocol, suffix, exchange.getRequestMethod(), headers, body, out,
                    (c, ct) -> {
                        status.set(c);
                        if (ct != null) {
                            exchange.getResponseHeaders().set("Content-Type", ct);
                        }
                    });
            status.set(code);
        } catch (Exception e) {
            String raw = e.getClass().getSimpleName() + ": " + e.getMessage()
                    + " path=" + path + " suffix=" + suffix
                    + " body=" + new String(body, 0, Math.min(body.length, 400), StandardCharsets.UTF_8);
            String escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"");
            byte[] err = ("{\"error\":\"" + escaped + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(502, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }
        byte[] resp = out.toByteArray();
        exchange.sendResponseHeaders(status.get(), resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }

    private void anthropicMessages(HttpExchange exchange) throws IOException {
        int hit = recordVendor(exchange);
        anthropicTurns.incrementAndGet();
        String body = vendorBody.get();
        // Key off conversation state, not hit count — dsh may open parallel first-turn requests.
        boolean afterTool = body != null && (body.contains("\"tool_result\"") || body.contains("\"tool_use_id\""));
        boolean stream = body == null || !body.contains("\"stream\":false");
        if (!afterTool) {
            pickToolFromRequest(body);
        }
        String tool = firstToolName.get();
        boolean toolTurn = !afterTool && tool != null && !tool.isBlank();
        if (!stream) {
            byte[] json;
            if (toolTurn) {
                String inputJson = firstToolArgsJson.get();
                json = ("{\"id\":\"msg_" + hit + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-e2e\","
                        + "\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_" + hit + "\",\"name\":\"" + tool
                        + "\",\"input\":" + inputJson + "}],\"stop_reason\":\"tool_use\","
                        + "\"usage\":{\"input_tokens\":12,\"output_tokens\":6}}").getBytes(StandardCharsets.UTF_8);
            } else {
                json = ("{\"id\":\"msg_" + hit + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-e2e\","
                        + "\"content\":[{\"type\":\"text\",\"text\":\"pong\"}],\"stop_reason\":\"end_turn\","
                        + "\"usage\":{\"input_tokens\":20,\"output_tokens\":4}}").getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            if (toolTurn) {
                String inputJson = firstToolArgsJson.get();
                String callId = "toolu_" + hit;
                // Claude expects event: lines + input_json_delta; dsh accepts the same wire.
                writeSse(out, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_" + hit
                        + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-e2e\",\"content\":[],\"usage\":{\"input_tokens\":12,\"output_tokens\":0}}}");
                writeSse(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\""
                        + callId + "\",\"name\":\"" + tool + "\",\"input\":{}}}");
                writeSse(out, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":"
                        + JSON.writeValueAsString(inputJson) + "}}");
                writeSse(out, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
                writeSse(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":6}}");
                writeSse(out, "message_stop", "{\"type\":\"message_stop\"}");
            } else {
                writeSse(out, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_" + hit
                        + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-e2e\",\"content\":[],\"usage\":{\"input_tokens\":20,\"output_tokens\":0}}}");
                writeSse(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
                writeSse(out, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"pong\"}}");
                writeSse(out, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
                writeSse(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":4}}");
                writeSse(out, "message_stop", "{\"type\":\"message_stop\"}");
            }
        }
    }

    /** Prefer a tool the CLI actually advertised on the first upstream request. */
    private void pickToolFromRequest(String body) {
        if (body == null || body.isBlank()) {
            return;
        }
        // Prefer shell tools the CLI can actually execute.
        if (body.contains("\"name\":\"bash\"") || body.contains("\"name\": \"bash\"")) {
            firstToolName.set("bash");
            firstToolArgsJson.set("{\"command\":\"echo pong\",\"description\":\"Echo pong\"}");
            return;
        }
        if (body.contains("\"name\":\"Bash\"") || body.contains("\"name\": \"Bash\"")) {
            firstToolName.set("Bash");
            firstToolArgsJson.set("{\"command\":\"echo pong\"}");
            return;
        }
        try {
            JsonNode tools = JSON.readTree(body).path("tools");
            if (!tools.isArray() || tools.isEmpty()) {
                return;
            }
            for (JsonNode t : tools) {
                String name = t.path("name").asText("");
                if (name.isBlank()) {
                    name = t.path("function").path("name").asText("");
                }
                if (name.isBlank() || name.contains(":")) {
                    continue; // skip capability tags like sandbox:policy
                }
                firstToolName.set(name);
                JsonNode props = t.path("input_schema").path("properties");
                if (!props.isObject()) {
                    props = t.path("function").path("parameters").path("properties");
                }
                if (props.has("command") && props.has("description")) {
                    firstToolArgsJson.set("{\"command\":\"echo pong\",\"description\":\"Echo pong\"}");
                } else if (props.has("command")) {
                    firstToolArgsJson.set("{\"command\":\"echo pong\"}");
                } else if (props.has("code") && props.has("description")) {
                    firstToolArgsJson.set("{\"code\":\"return 'pong'\",\"description\":\"return pong\"}");
                } else if (props.has("path")) {
                    firstToolArgsJson.set("{\"path\":\".\"}");
                } else {
                    firstToolArgsJson.set("{}");
                }
                return;
            }
        } catch (Exception ignored) {
            // fall through to regex
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"name\"\\s*:\\s*\"([a-z][a-z0-9_]*)\"")
                .matcher(body);
        if (m.find()) {
            firstToolName.set(m.group(1));
            firstToolArgsJson.set(m.group(1).equals("bash")
                    ? "{\"command\":\"echo pong\",\"description\":\"Echo pong\"}"
                    : "{}");
        }
    }

    private static void writeSse(OutputStream out, String json) throws IOException {
        writeSse(out, null, json);
    }

    private static void writeSse(OutputStream out, String event, String json) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (event != null && !event.isBlank()) {
            sb.append("event: ").append(event).append('\n');
        }
        sb.append("data: ").append(json).append("\n\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void openaiChat(HttpExchange exchange) throws IOException {
        recordVendor(exchange);
        String req = vendorBody.get();
        boolean stream = req != null && req.contains("\"stream\":true");
        if (stream) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                writeSse(out, "{\"id\":\"chat_e2e\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"pong\"},\"finish_reason\":null}]}");
                writeSse(out, "{\"id\":\"chat_e2e\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":3,\"total_tokens\":12}}");
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        byte[] body = """
                {"id":"chat_e2e","choices":[{"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":9,"completion_tokens":3}}
                """.replace("\n", "").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private void openaiResponses(HttpExchange exchange) throws IOException {
        recordVendor(exchange);
        // Codex 0.17x may call /responses (HTTP) or websocket; serve both path styles via createContext aliases.
        byte[] body = """
                {"id":"resp_e2e","object":"response","status":"completed",
                 "output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"pong"}]}],
                 "usage":{"input_tokens":9,"output_tokens":3,"total_tokens":12}}
                """.replace("\n", "").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private int recordVendor(HttpExchange exchange) throws IOException {
        int n = vendorHits.incrementAndGet();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null) {
            auth = exchange.getRequestHeaders().getFirst("x-api-key");
        }
        vendorAuths.add(auth);
        try (InputStream in = exchange.getRequestBody()) {
            String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            vendorBody.set(body);
            vendorBodies.add(body);
        }
        return n;
    }
}
