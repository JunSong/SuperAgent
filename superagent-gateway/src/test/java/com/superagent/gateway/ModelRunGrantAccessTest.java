package com.superagent.gateway;

import com.sun.net.httpserver.HttpServer;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.gateway.ModelRunLease;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Alternate {@link ModelRunGrantAccess} can drive the same proxy / controller consumption path. */
class ModelRunGrantAccessTest {

    private HttpServer stub;
    private final AtomicInteger hits = new AtomicInteger();
    private String stubBase;

    @BeforeEach
    void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/anthropic/v1/messages", exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] ok = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        stub.start();
        stubBase = "http://127.0.0.1:" + stub.getAddress().getPort() + "/anthropic";
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    @Test
    void alternateAccessResolvesAndBlocksRevokedBeforeOutbound() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC);
        MapStore access = new MapStore(clock);
        ModelRunLease lease = TenantContext.call("co1",
                () -> access.issue("t", "r", "alice", "deepseek", "deepseek-chat", Duration.ofMinutes(5)));
        ModelRunGrant grant = access.require("Bearer " + lease.token());
        assertThat(grant.companyId()).isEqualTo("co1");
        assertThat(grant.runId()).isEqualTo("r");

        CredentialService credentials = mock(CredentialService.class);
        when(credentials.current(eq("deepseek")))
                .thenReturn(new CredentialService.Choice(new RunCredential("k1", stubBase, "sk", false)));
        UpstreamProxy proxy = new UpstreamProxy(credentials, HttpClient.newHttpClient(), clock);
        proxy.setGrants(access);

        int status = proxy.forward(grant, "anthropic", "/v1/messages", "POST", Map.of(),
                "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                new ByteArrayOutputStream(), (c, ct) -> { });
        assertThat(status).isEqualTo(200);
        assertThat(hits.get()).isEqualTo(1);

        access.revoke(lease.token());
        assertThatThrownBy(() -> proxy.forward(grant, "anthropic", "/v1/messages", "POST", Map.of(),
                "{\"model\":\"deepseek-chat\"}".getBytes(StandardCharsets.UTF_8),
                new ByteArrayOutputStream(), (c, ct) -> { }))
                .isInstanceOf(ModelRunGrants.UnauthorizedGatewayException.class);
        assertThat(hits.get()).isEqualTo(1); // no second upstream call
    }

    /** Minimal in-memory stand-in proving the access contract is not tied to {@link ModelRunGrants}. */
    static final class MapStore implements ModelRunGrantAccess {
        private final Map<String, ModelRunGrant> byToken = new ConcurrentHashMap<>();
        private final Clock clock;

        MapStore(Clock clock) {
            this.clock = clock;
        }

        ModelRunLease issue(String turnId, String runId, String payer, String cli, String model, Duration ttl) {
            String company = TenantContext.require();
            String token = "alt-" + runId;
            ModelRunGrant g = new ModelRunGrant(token, company, payer, turnId, runId, cli, model,
                    clock.instant().plus(ttl), false);
            byToken.put(token, g);
            return new ModelRunLease(token, "http://gw", runId, turnId, cli, model);
        }

        void revoke(String token) {
            byToken.computeIfPresent(token, (k, g) -> g.revoke());
        }

        @Override
        public ModelRunGrant require(String authorizationHeader) {
            String token = ModelRunGrants.extractToken(authorizationHeader);
            ModelRunGrant g = byToken.get(token);
            if (g == null || !g.usable(clock.instant())) {
                throw new ModelRunGrants.UnauthorizedGatewayException("invalid or revoked run token");
            }
            return g;
        }

        @Override
        public Optional<ModelRunGrant> find(String token) {
            return Optional.ofNullable(byToken.get(token));
        }

        @Override
        public void requireUsable(ModelRunGrant grant) {
            var live = find(grant.token()).filter(g -> g.usable(clock.instant()));
            if (live.isEmpty()) {
                throw new ModelRunGrants.UnauthorizedGatewayException("invalid or revoked run token");
            }
        }
    }
}
