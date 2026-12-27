package com.superagent.worker.gateway;

import com.superagent.core.error.ForbiddenException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRoutePolicyTest {

    private static byte[] body(String model) {
        return ("{\"model\":\"" + model + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static void anthropic(String suffix, String grant, String requested) {
        GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_ANTHROPIC, "POST", suffix, grant,
                grant == null ? java.util.Set.of() : java.util.Set.of(grant, "haiku"), body(requested));
    }

    @Test
    void anthropicAllowsMessagesAndCountTokensOnly() {
        assertThatCode(() -> anthropic("/v1/messages", "m", "m")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages/count_tokens", "m", "m")).doesNotThrowAnyException();
        assertThatThrownBy(() -> anthropic("/v1/models", "m", "m")).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void modelMatchIsSoftButStillRefusesADifferentModel() {
        assertThatCode(() -> anthropic("/v1/messages", "deepseek-chat", "DeepSeek-Chat")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "deepseek-chat", "deepseek/deepseek-chat")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "opus", "claude-opus-4")).doesNotThrowAnyException();

        assertThatThrownBy(() -> anthropic("/v1/messages", "deepseek-chat", "claude-opus-4"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> anthropic("/v1/messages", "opus", "claudeopus"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void geminiNativePathsCarryTheModelInThePath() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_GEMINI, "POST",
                "/v1beta/models/gemini-2.5-pro:generateContent", "gemini-2.5-pro",
                java.util.Set.of("gemini-2.5-pro"), body)).doesNotThrowAnyException();
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_GEMINI, "POST",
                "/v1beta/models/gemini-2.5-pro:streamGenerateContent", "gemini-2.5-pro",
                java.util.Set.of("gemini-2.5-pro"), body)).doesNotThrowAnyException();
        // another model, another path, or a GET: refused
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_GEMINI, "POST",
                "/v1beta/models/gemini-2.0-flash:generateContent", "gemini-2.5-pro",
                java.util.Set.of("gemini-2.5-pro"), body)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_GEMINI, "POST",
                "/v1beta/models:list", "gemini-2.5-pro", java.util.Set.of("gemini-2.5-pro"), body))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_GEMINI, "GET",
                "/v1beta/models/gemini-2.5-pro:generateContent", "gemini-2.5-pro",
                java.util.Set.of("gemini-2.5-pro"), body)).isInstanceOf(ForbiddenException.class);
        assertThat(GatewayRoutePolicy.geminiModel("/v1beta/models/gemini-2.5-pro:generateContent"))
                .isEqualTo("gemini-2.5-pro");
    }

    @Test
    void anthropicHelperHaikuMatchesOnlyWhenTheTokenAllowsIt() {
        // Claude Code side-calls often use Haiku under a Sonnet/Opus conversation grant: the token's set says so.
        assertThatCode(() -> anthropic("/v1/messages", "claude-sonnet-4", "claude-haiku-4-5")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "opus", "claude-haiku-4-5")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "claude-sonnet-4", "claude-sonnet-4")).doesNotThrowAnyException();
        assertThatThrownBy(() -> anthropic("/v1/messages", "claude-sonnet-4", "deepseek-chat"))
                .isInstanceOf(ForbiddenException.class);
        // Without haiku in the set, a helper call is refused (no "same family" pass any more).
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_ANTHROPIC, "POST",
                "/v1/messages", "claude-sonnet-4", java.util.Set.of("claude-sonnet-4"), body("claude-haiku-4-5")))
                .isInstanceOf(ForbiddenException.class);
        // A request without a model is refused.
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_ANTHROPIC, "POST",
                "/v1/messages", "claude-sonnet-4", java.util.Set.of("claude-sonnet-4"),
                "{}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void codebuddyMiniMaxAndQoderHaveTheirOwnPathsAndQoderMayListModels() {
        // CodeBuddy: OpenAI Chat Completions under /v2.
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_CODEBUDDY, "POST",
                "/v2/chat/completions", "glm-5.2", java.util.Set.of("glm-5.2"), body("glm-5.2")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_CODEBUDDY, "POST",
                "/v1/chat/completions", "glm-5.2", java.util.Set.of("glm-5.2"), body("glm-5.2")))
                .isInstanceOf(ForbiddenException.class);

        // MiniMax: Anthropic-compatible Messages.
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_MINIMAX, "POST",
                "/v1/messages", "MiniMax-M3.1-Flash", java.util.Set.of("MiniMax-M3.1-Flash"),
                body("MiniMax-M3.1-Flash")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_MINIMAX, "POST",
                "/v1/models", "MiniMax-M3.1-Flash", java.util.Set.of("MiniMax-M3.1-Flash"),
                body("MiniMax-M3.1-Flash")))
                .isInstanceOf(ForbiddenException.class);

        // Qoder: Responses-style inference, plus the model catalogue GET the CLI reads first.
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_QODER, "POST",
                "/api/v1/responses", "auto", java.util.Set.of("auto"), body("auto")))
                .doesNotThrowAnyException();
        assertThatCode(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_QODER, "GET",
                "/api/v3/model/list", "auto", java.util.Set.of("auto"), new byte[0]))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_QODER, "GET",
                "/api/v1/responses", "auto", java.util.Set.of("auto"), new byte[0]))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_QODER, "POST",
                "/api/v1/responses", "auto", java.util.Set.of("auto"), body("other-model")))
                .isInstanceOf(ForbiddenException.class);
    }
}
