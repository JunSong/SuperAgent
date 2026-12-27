package com.superagent.platform.provider;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A CLI the gateway doesn't proxy never gets the company Key. */
class CliKeyPolicyTest {

    private static RunCredential key(String apiKey) {
        return new RunCredential("k1", "https://api.google.com", apiKey, false);
    }

    @Test
    void aCliTheGatewayDoesNotProxyIsRefusedTheCompanyKey() {
        CliKeyPolicy policy = new CliKeyPolicy();
        assertThatThrownBy(() -> policy.check("future-cli", key("sk-company")))
                .isInstanceOf(ForbiddenException.class).hasMessageContaining("future-cli")
                .hasMessageContaining("模型网关");
        // The gateway-proxied CLIs get a run token, and runs with no company key (own computer) are untouched.
        assertThatCode(() -> policy.check("claude", key("run-token"))).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("gemini", key("run-token"))).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("codebuddy", key("run-token"))).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("minimax", key("run-token"))).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("qoder", key("run-token"))).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("gemini", null)).doesNotThrowAnyException();
        assertThatCode(() -> policy.check("gemini", new RunCredential("e", null, "", false))).doesNotThrowAnyException();
    }
}
