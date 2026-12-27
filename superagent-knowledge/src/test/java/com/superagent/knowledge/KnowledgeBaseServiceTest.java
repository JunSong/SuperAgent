package com.superagent.knowledge;

import com.superagent.api.knowledge.AuthorizeKnowledgeBaseRequest;
import com.superagent.api.knowledge.CreateKnowledgeBaseRequest;
import com.superagent.api.knowledge.KnowledgeAuthDto;
import com.superagent.api.knowledge.KnowledgeBaseDto;
import com.superagent.api.knowledge.KnowledgeOAuthSettings;
import com.superagent.api.knowledge.UpdateKnowledgeBaseRequest;
import com.superagent.core.error.ConflictException;
import com.superagent.core.knowledge.KnowledgeAdapter;
import com.superagent.core.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeBaseServiceTest {

    private final KnowledgeSearchServiceTest.Bases store = new KnowledgeSearchServiceTest.Bases();
    private final SecretCipher cipher = mock(SecretCipher.class);
    private final KnowledgeAdapters adapters = new KnowledgeAdapters(List.of(
            new FakeAdapter("feishu_docs", KnowledgeAdapter.Access.CONNECTOR, Set.of()),
            new FakeAdapter("lightrag", KnowledgeAdapter.Access.BASE, Set.of())));
    private final KnowledgeCredentialService credentials = new KnowledgeCredentialService(store, cipher,
            new KnowledgeOAuthService(store, cipher), adapters);
    private final KnowledgeBaseService service = new KnowledgeBaseService(store,
            new KnowledgeMcpTester(store, new McpKnowledgeClient(credentials), adapters, credentials), credentials, cipher,
            adapters);

    @Test
    void anMcpBaseSearchesThroughAnMcpListServerWithEachPersonsOwnAuthorization() {
        KnowledgeMcpConnectors connectors = mock(KnowledgeMcpConnectors.class);
        when(connectors.allowed("kb-mcp")).thenReturn(true);
        when(connectors.allowed("kb-mcp-2")).thenReturn(true);
        service.setMcpConnectors(connectors);
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("kb", "mcp", null, null, "oauth",
                null, null, "not-on-the-list")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("个人授权");

        KnowledgeBaseDto base = service.create(new CreateKnowledgeBaseRequest("kb", "mcp",
                "https://ignored.example/mcp", null, "per_user_key", null, null, "kb-mcp"));
        assertThat(base.connectorId()).isEqualTo("kb-mcp");
        assertThat(base.endpoint()).isNull();
        assertThat(base.authMode()).isEqualTo("connector");

        assertThat(service.update(base.id(), new UpdateKnowledgeBaseRequest(null, null, null, null, null, null,
                "kb-mcp-2")).connectorId()).isEqualTo("kb-mcp-2");
    }

    @Test
    void refusesPlainHttpAndLoopbackEndpoints() {
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("kb", "mcp",
                "http://example.com", null, "oauth")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https");
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("kb", "mcp",
                "https://127.0.0.1/mcp", null, "oauth")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("kb", "mcp", null, null, "oauth")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("地址");
    }

    @Test
    void anAdapterBaseIsAnInstalledAdapterWithTheWayInItNeeds() {
        // Over a connector: no address, and always the person's connector authorisation, whatever was asked.
        KnowledgeBaseDto feishu = service.create(new CreateKnowledgeBaseRequest("飞书文档", "adapter", null, null,
                "none", null, "feishu_docs"));
        assertThat(feishu.adapter()).isEqualTo("feishu_docs");
        assertThat(feishu.authMode()).isEqualTo("connector");
        assertThat(feishu.endpoint()).isNull();
        assertThatThrownBy(() -> service.authorize(feishu.id(), "ada", new AuthorizeKnowledgeBaseRequest("k", null)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("连接");

        // A server: an https public address, and the base's own way in; its adapter survives an edit.
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("RAG", "adapter", null, null,
                "per_user_key", null, "lightrag"))).isInstanceOf(IllegalArgumentException.class);
        KnowledgeBaseDto rag = service.create(new CreateKnowledgeBaseRequest("RAG", "adapter",
                "https://example.com", null, "per_user_key", null, "lightrag"));
        service.update(rag.id(), new UpdateKnowledgeBaseRequest(null, null, "{\"mode\":\"local\"}", null, null));
        assertThat(service.list()).filteredOn(b -> b.id().equals(rag.id())).singleElement()
                .satisfies(b -> assertThat(b.adapter()).isEqualTo("lightrag"));
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("x", "adapter", null, null, "none",
                null, "nope"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("x", "mcp", "https://example.com/mcp",
                null, "connector"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesToDeleteTheBuiltInBase() {
        assertThatThrownBy(() -> service.delete("builtin")).isInstanceOf(ConflictException.class);
    }

    @Test
    void storesAPersonsOwnKeyEncryptedAndCanRevokeIt() {
        when(cipher.encrypt("key-1")).thenReturn("enc-1");
        KnowledgeBaseDto base = service.create(new CreateKnowledgeBaseRequest("飞书", "mcp",
                "https://example.com/mcp", null, "per_user_key"));

        KnowledgeAuthDto auth = service.authorize(base.id(), "ada",
                new AuthorizeKnowledgeBaseRequest("key-1", null));

        assertThat(auth.status()).isEqualTo("ok");
        assertThat(service.auths("ada")).singleElement()
                .satisfies(a -> assertThat(a.status()).isEqualTo("ok"));

        service.revoke(base.id(), "ada");
        assertThat(service.auths("ada")).singleElement()
                .satisfies(a -> assertThat(a.status()).isEqualTo("revoked"));
    }

    @Test
    void changingTheAddressDropsEveryonesKey() {
        when(cipher.encrypt("key-1")).thenReturn("enc-1");
        KnowledgeBaseDto base = service.create(new CreateKnowledgeBaseRequest("飞书", "mcp",
                "https://example.com/mcp", null, "per_user_key"));
        service.authorize(base.id(), "ada", new AuthorizeKnowledgeBaseRequest("key-1", null));

        service.update(base.id(), new UpdateKnowledgeBaseRequest(null,
                "https://example.org/mcp", null, null, null));

        assertThat(service.auths("ada")).singleElement()
                .satisfies(a -> assertThat(a.status()).isEqualTo("needs_auth"));
    }

    @Test
    void anOAuthBaseNeedsItsAppAndNeverShowsTheSecret() {
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("飞书", "mcp",
                "https://example.com/mcp", null, "oauth")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Client ID");
        assertThatThrownBy(() -> service.create(new CreateKnowledgeBaseRequest("飞书", "mcp",
                "https://example.com/mcp", null, "oauth", new KnowledgeOAuthSettings("https://example.com/authorize",
                "https://127.0.0.1/token", "app", "s3cret", null, false))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Token");

        when(cipher.encrypt("s3cret")).thenReturn("enc-secret");
        KnowledgeBaseDto base = service.create(new CreateKnowledgeBaseRequest("飞书", "mcp",
                "https://example.com/mcp", "{\"tool\":\"search\"}", "oauth", new KnowledgeOAuthSettings(
                "https://example.com/authorize", "https://example.com/token", "app", "s3cret", "docs:read", false)));
        assertThat(base.oauth()).isEqualTo(new KnowledgeOAuthSettings("https://example.com/authorize",
                "https://example.com/token", "app", null, "docs:read", true));
        assertThat(store.find(base.id()).orElseThrow().config()).contains("enc-secret").doesNotContain("s3cret")
                .contains("\"tool\":\"search\"");
        assertThatThrownBy(() -> service.authorize(base.id(), "ada", new AuthorizeKnowledgeBaseRequest("k", null)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("OAuth");

        // A blank secret keeps the saved one; another client id is another app, so everyone signs in again.
        store.saveAuth(new com.superagent.core.knowledge.KnowledgeBaseAuth(base.id(), "ada", "ok", "enc-token",
                java.time.Instant.now(), null));
        service.update(base.id(), new UpdateKnowledgeBaseRequest(null, null, null, null, null,
                new KnowledgeOAuthSettings("https://example.com/authorize", "https://example.com/token", "app-2",
                        "", "docs:read", false)));
        assertThat(store.find(base.id()).orElseThrow().config()).contains("enc-secret", "app-2");
        assertThat(store.auth(base.id(), "ada")).isEmpty();
    }
}
