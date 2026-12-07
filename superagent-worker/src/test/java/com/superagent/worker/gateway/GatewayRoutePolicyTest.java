package com.superagent.worker.gateway;

import com.superagent.core.error.ForbiddenException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayRoutePolicyTest {

    private static byte[] body(String model) {
        return ("{\"model\":\"" + model + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static void anthropic(String suffix, String grant, String requested) {
        GatewayRoutePolicy.assertAllowed(UpstreamProxy.PROTOCOL_ANTHROPIC, "POST", suffix, grant, body(requested));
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
    void anthropicHelperHaikuMatchesSonnetOrOpusGrant() {
        // Claude Code side-calls often use Haiku under a Sonnet/Opus conversation grant.
        assertThatCode(() -> anthropic("/v1/messages", "claude-sonnet-4", "claude-haiku-4-5")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "opus", "claude-haiku-4-5")).doesNotThrowAnyException();
        assertThatCode(() -> anthropic("/v1/messages", "claude-sonnet-4", "claude-sonnet-4")).doesNotThrowAnyException();
        assertThatThrownBy(() -> anthropic("/v1/messages", "claude-sonnet-4", "deepseek-chat"))
                .isInstanceOf(ForbiddenException.class);
    }
}
