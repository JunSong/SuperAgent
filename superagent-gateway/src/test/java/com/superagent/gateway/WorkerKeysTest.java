package com.superagent.gateway;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.GatewayLimits;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.gateway.WorkerGateway;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.StagedFile;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 12-06: a Worker's gateway gets the company's key per call, only for runs sent to it, while they last. */
class WorkerKeysTest {

    private final ModelRunGrants grants = new ModelRunGrants(Clock.systemUTC());
    private final CredentialService credentials = mock(CredentialService.class);
    private final UsageRecorder recorder = mock(UsageRecorder.class);
    private final WorkerKeys keys;

    WorkerKeysTest() {
        @SuppressWarnings("unchecked")
        ObjectProvider<UsageRecorder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(recorder);
        keys = new WorkerKeys(grants, credentials, new GatewayShadowUsage(provider),
                new GatewayLimiter(() -> GatewayLimits.UNLIMITED, Clock.systemUTC()), Clock.systemUTC());
    }

    @Test
    void aRunsTokenGetsTheCompanysKeyOnTheWorkerItWasSentToAloneWhileItLasts() {
        RunCredential first = new RunCredential("k1", null, "sk-first", false);
        RunCredential second = new RunCredential("k2", "https://relay.example.com/", "sk-second", true);
        when(credentials.current("claude", "claude-sonnet-4")).thenReturn(new CredentialService.Choice(first));
        when(credentials.failover(eq("claude"), eq("claude-sonnet-4"), argThat(c -> "k1".equals(c.id())), eq("HTTP 429")))
                .thenReturn(Optional.of(new CredentialService.Choice(second)));
        ModelRunLease lease = TenantContext.call("acme",
                () -> grants.issue("turn", "run-1", "alice", "claude", "claude-sonnet-4", Duration.ofMinutes(5)));
        assertThat(lease.gatewayBaseUrl()).isEqualTo("${model-gateway}/model/anthropic");

        assertThatThrownBy(() -> keys.key("w1", lease.token(), "call", null, null)).isInstanceOf(WorkerGateway.BadToken.class);
        TenantContext.run("acme", () -> keys.sentTo("w1",
                LaunchSpec.of(List.of("claude"), Path.of("/w")).env(Map.of("ANTHROPIC_AUTH_TOKEN", lease.token()))));
        TenantContext.run("acme", () -> keys.sentTo("w2", // the same token in a later run elsewhere: still w1's
                LaunchSpec.of(List.of("claude"), Path.of("/w")).env(Map.of("ANTHROPIC_AUTH_TOKEN", lease.token()))));

        WorkerGateway.Key k = keys.key("w1", lease.token(), "call", null, null).orElseThrow();
        assertThat(k).extracting(WorkerGateway.Key::id, WorkerGateway.Key::protocol, WorkerGateway.Key::model,
                WorkerGateway.Key::apiKey).containsExactly("k1", "anthropic", "claude-sonnet-4", "sk-first");
        assertThat(k.baseUrl()).startsWith("https://"); // the vendor's own address when the key has none
        assertThat(keys.key("w1", lease.token(), "call", "k1", "HTTP 429").orElseThrow())
                .extracting(WorkerGateway.Key::apiKey, WorkerGateway.Key::baseUrl, WorkerGateway.Key::bearer)
                .containsExactly("sk-second", "https://relay.example.com", true);
        assertThatThrownBy(() -> keys.key("w2", lease.token(), "call", null, null)).isInstanceOf(WorkerGateway.BadToken.class);

        keys.used("w1", lease.token(), "claude-sonnet-4", 10, 5, 0, 0);
        ArgumentCaptor<UsageContext> ctx = ArgumentCaptor.forClass(UsageContext.class);
        verify(recorder).record(ctx.capture(), any(String.class));
        assertThat(ctx.getValue()).extracting(UsageContext::source, UsageContext::user, UsageContext::runId)
                .containsExactly(UsageContext.SOURCE_GATEWAY, "alice", "run-1");

        grants.revoke(lease.token());
        assertThatThrownBy(() -> keys.key("w1", lease.token(), "call", null, null)).isInstanceOf(WorkerGateway.BadToken.class);
    }

    @Test
    void gatewayUsageCarriesTheRunsAttributionAndItsCacheSplitIntoTokens() {
        when(credentials.current("claude", "claude-sonnet-4")).thenReturn(new CredentialService.Choice(
                new RunCredential("k1", null, "sk-first", false)));
        ModelRunLease lease = TenantContext.call("acme", () -> grants.issue("turn-1", "run-1", "alice", "claude",
                "claude-sonnet-4", Duration.ofMinutes(5),
                new com.superagent.core.gateway.RunAttribution("agent-1", "task-1", "sess-1", "msg-1", "develop")));
        TenantContext.run("acme", () -> keys.sentTo("w1",
                LaunchSpec.of(List.of("claude"), Path.of("/w")).env(Map.of("ANTHROPIC_AUTH_TOKEN", lease.token()))));
        assertThat(keys.key("w1", lease.token(), "call", null, null)).isPresent();

        keys.used("w1", lease.token(), "claude-sonnet-4", 10, 5, 30, 40);

        ArgumentCaptor<UsageContext> ctx = ArgumentCaptor.forClass(UsageContext.class);
        ArgumentCaptor<String> tokens = ArgumentCaptor.forClass(String.class);
        verify(recorder).record(ctx.capture(), tokens.capture());
        assertThat(ctx.getValue()).extracting(UsageContext::agentId, UsageContext::taskId, UsageContext::sessionId,
                UsageContext::messageId, UsageContext::step, UsageContext::runId)
                .containsExactly("agent-1", "task-1", "sess-1", "msg-1", "develop", "run-1");
        assertThat(tokens.getValue()).contains("\"input\":10", "\"cacheRead\":30", "\"cacheWrite\":40",
                "\"output\":5");
    }

    @Test
    void theLimitIsCheckedOnTheFirstAskOnlyAndAFinishedCallFreesItsSlot() {
        ModelRunGrants limited = new ModelRunGrants(Clock.systemUTC());
        GatewayLimiter limiter = new GatewayLimiter(() -> new GatewayLimits(0, 1, 0, 0), Clock.systemUTC());
        @SuppressWarnings("unchecked")
        ObjectProvider<UsageRecorder> provider = mock(ObjectProvider.class);
        WorkerKeys k = new WorkerKeys(limited, credentials, new GatewayShadowUsage(provider), limiter,
                Clock.systemUTC());
        when(credentials.current("claude", "claude-sonnet-4")).thenReturn(new CredentialService.Choice(
                new RunCredential("k1", null, "sk-first", false)));
        when(credentials.failover(eq("claude"), eq("claude-sonnet-4"), argThat(c -> "k1".equals(c.id())), eq("HTTP 429")))
                .thenReturn(Optional.of(new CredentialService.Choice(
                        new RunCredential("k2", null, "sk-second", false))));
        ModelRunLease lease = TenantContext.call("acme",
                () -> limited.issue("turn", "run-1", "alice", "claude", "claude-sonnet-4", Duration.ofMinutes(5)));
        TenantContext.run("acme", () -> k.sentTo("w1",
                LaunchSpec.of(List.of("claude"), Path.of("/w")).env(Map.of("ANTHROPIC_AUTH_TOKEN", lease.token()))));

        assertThat(k.key("w1", lease.token(), "call-1", null, null)).isPresent();
        assertThatThrownBy(() -> k.key("w1", lease.token(), "call-2", null, null))
                .isInstanceOf(WorkerGateway.RateLimited.class);
        assertThat(k.key("w1", lease.token(), "call-1", "k1", "HTTP 429"))
                .as("asking past a failed key for the same call isn't a new call").isPresent();
        k.callEnded("w1", lease.token(), "call-1");
        assertThat(k.key("w1", lease.token(), "call-2", null, null)).isPresent();
    }

    @Test
    void aTokenInAStagedConfigIsBoundTooAndACompanyWithoutAKeyGetsNone() {
        when(credentials.current("kimi", "kimi-k2")).thenReturn(new CredentialService.Choice(null));
        ModelRunLease lease = TenantContext.call("acme",
                () -> grants.issue("turn", "run-2", "bob", "kimi", "kimi-k2", Duration.ofMinutes(5)));
        TenantContext.run("acme", () -> keys.sentTo("w1", LaunchSpec.of(List.of("kimi"), Path.of("/w"))
                .stage(StagedFile.text("${run}/config.toml", "api_key = \"" + lease.token() + "\""))));

        assertThatThrownBy(() -> keys.key("w1", lease.token(), "call", null, null)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void newProtocolsUseTheirVendorsDefaultEndpointWhenTheKeyHasNoAddress() {
        assertThat(keyFor("minimax", new RunCredential("k1", null, "sk-m", false)).baseUrl())
                .isEqualTo("https://api.minimaxi.com/anthropic");
        assertThat(keyFor("qoder", new RunCredential("k1", null, "pat", false)).baseUrl())
                .isEqualTo("https://gateway.qoder.com.cn/qsvr");
        assertThat(keyFor("codebuddy", new RunCredential("k1", null, "sk-c", false)).baseUrl())
                .isEqualTo("https://copilot.tencent.com");
    }

    @Test
    void dedicatedQoderInstanceAndCodeBuddyPublicRegionMapToTheirGatewayAddresses() {
        assertThat(keyFor("qoder", new RunCredential("k1", "https://acme.vpc.qoder.com.cn", "pat", false)).baseUrl())
                .isEqualTo("https://acme-gateway.vpc.qoder.com.cn");
        keys.setSettings(new com.superagent.core.settings.SystemSettingStore() {
            private final Map<String, String> values = Map.of("codebuddy.internet-environment", "public");

            @Override
            public Map<String, String> all() {
                return values;
            }

            @Override
            public void put(String key, String value) {
            }
        });
        assertThat(keyFor("codebuddy", new RunCredential("k1", null, "sk-c", false)).baseUrl())
                .isEqualTo("https://www.codebuddy.ai");
    }

    private WorkerGateway.Key keyFor(String cli, RunCredential company) {
        when(credentials.current(cli, "m")).thenReturn(new CredentialService.Choice(company));
        ModelRunLease lease = TenantContext.call("acme",
                () -> grants.issue("turn-" + cli, "run-" + cli, "alice", cli, "m", Duration.ofMinutes(5)));
        TenantContext.run("acme", () -> keys.sentTo("w1", LaunchSpec.of(List.of(cli), Path.of("/w"))
                .env(Map.of("K", lease.token()))));
        return keys.key("w1", lease.token(), "call-" + cli, null, null).orElseThrow();
    }
}
