package com.superagent.core.security;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What a run prints is masked before anyone sees it, and a run's process doesn't get the server's secrets. */
class SecretSafetyTest {

    @Test
    void secretsInARunsOutputAreMasked() {
        SecretRedactor r = new SecretRedactor(List.of("my-own-pool-key-123456"));
        String env = """
                ANTHROPIC_API_KEY=my-own-pool-key-123456
                SUPERAGENT_STORAGE_MYSQL_PASSWORD=Xk29fjq0Lw
                SUPERAGENT_SECRET_KEY=q83JdksA0wm2+Lr9vQ==
                DEEPSEEK_API_KEY=sk-4f9a8b7c6d5e4f3a2b1c0d9e
                Authorization: Bearer abcDEF123456ghiJKL
                LANG=zh_CN.UTF-8
                """;
        String out = r.redact(env);
        assertThat(out).doesNotContain("my-own-pool-key-123456", "Xk29fjq0Lw", "q83JdksA0wm2", "sk-4f9a8b7c", "abcDEF123456");
        assertThat(out).contains("LANG=zh_CN.UTF-8"); // ordinary settings stay readable

        // Prose and code that only mention a secret are left alone.
        assertThat(r.redact("password: required, token=getToken()")).isEqualTo("password: required, token=getToken()");

        // Usage bookkeeping isn't text: its "input_tokens" numbers must survive.
        AgentEvent tokens = new AgentEvent("s", null, 1, AgentEventType.TOKENS, "{\"input_tokens\":123456}", Instant.now());
        assertThat(r.redact(tokens)).isSameAs(tokens);
        AgentEvent tool = new AgentEvent("s", null, 2, AgentEventType.TOOL_RESULT, "key=my-own-pool-key-123456", Instant.now());
        assertThat(r.redact(tool).payload()).isEqualTo("key=" + SecretRedactor.MASK);
    }

    @Test
    void aChildProcessGetsOnlyTheAllowlist() {
        ProcessBuilder pb = new ProcessBuilder("true");
        pb.environment().put("SUPERAGENT_STORAGE_MYSQL_PASSWORD", "x");
        pb.environment().put("DEEPSEEK_API_KEY", "x");
        pb.environment().put("JAVA_HOME", "/jdk");
        pb.environment().put("PATH", "/bin");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HTTPS_PROXY", "http://proxy:7890");

        ChildEnvironment.limit(pb, "JAVA_HOME");

        assertThat(pb.environment()).containsKeys("PATH", "LC_ALL", "HTTPS_PROXY", "JAVA_HOME")
                .doesNotContainKeys("SUPERAGENT_STORAGE_MYSQL_PASSWORD", "DEEPSEEK_API_KEY");
    }
}
