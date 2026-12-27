package com.superagent.knowledge;

import com.superagent.core.knowledge.KnowledgeAuthMode;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseAuth;
import com.superagent.core.knowledge.KnowledgeBaseKind;
import com.superagent.core.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeCredentialServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");

    private final KnowledgeSearchServiceTest.Bases store = new KnowledgeSearchServiceTest.Bases();
    private final SecretCipher cipher = mock(SecretCipher.class);
    private final KnowledgeCredentialService credentials = new KnowledgeCredentialService(store, cipher,
            new KnowledgeOAuthService(store, cipher), new KnowledgeAdapters(java.util.List.of()));

    private static KnowledgeBase base(KnowledgeAuthMode mode) {
        return new KnowledgeBase("kb-mcp", "飞书", KnowledgeBaseKind.MCP, "https://example.test/mcp", null,
                true, mode, "unknown", null, null, NOW, NOW);
    }

    @Test
    void anMcpListBaseUsesThePersonsOwnAuthorizationOfThatServer() {
        KnowledgeMcpConnectors connectors = mock(KnowledgeMcpConnectors.class);
        credentials.setMcpConnectors(connectors);
        KnowledgeBase base = new KnowledgeBase("kb-list", "内部", KnowledgeBaseKind.MCP, null,
                "{\"connector\":\"kb-mcp\"}", true, KnowledgeAuthMode.CONNECTOR, "unknown", null, null, NOW, NOW);
        when(connectors.authorised("kb-mcp", "ada")).thenReturn(true);
        assertThat(credentials.canSearch("ada", base)).isTrue();
        assertThat(credentials.status(base, "ada")).isEqualTo(KnowledgeBaseAuth.OK);
        assertThat(credentials.canSearch("bob", base)).isFalse();
        assertThat(credentials.status(base, "bob")).isEqualTo(KnowledgeBaseAuth.NEEDS_AUTH);
    }

    @Test
    void aPerPersonBaseNeedsALiveAuthorisation() {
        KnowledgeBase base = base(KnowledgeAuthMode.PER_USER_KEY);
        assertThat(credentials.canSearch("ada", base)).isFalse();
        assertThat(credentials.status(base, "ada")).isEqualTo(KnowledgeBaseAuth.NEEDS_AUTH);

        when(cipher.encrypt("key-1")).thenReturn("enc-1");
        when(cipher.decrypt("enc-1")).thenReturn("key-1");
        credentials.authorize(base, "ada", "key-1", null);

        assertThat(credentials.canSearch("ada", base)).isTrue();
        assertThat(credentials.credential(base, "ada")).contains("key-1");
        assertThat(credentials.status(base, "ada")).isEqualTo(KnowledgeBaseAuth.OK);
        verify(cipher).encrypt("key-1");
    }

    @Test
    void revokingOrExpiringTakesTheAuthorisationAway() {
        KnowledgeBase base = base(KnowledgeAuthMode.PER_USER_KEY);
        when(cipher.encrypt("key-1")).thenReturn("enc-1");
        when(cipher.decrypt("enc-1")).thenReturn("key-1");

        credentials.authorize(base, "ada", "key-1", null);
        credentials.revoke(base, "ada");
        assertThat(credentials.canSearch("ada", base)).isFalse();
        assertThat(credentials.status(base, "ada")).isEqualTo(KnowledgeBaseAuth.REVOKED);

        credentials.authorize(base, "ada", "key-1", Instant.EPOCH);
        assertThat(credentials.canSearch("ada", base)).isFalse();
        assertThat(credentials.status(base, "ada")).isEqualTo(KnowledgeBaseAuth.EXPIRED);
    }

    @Test
    void builtInAndPublicBasesNeedNoAuthorisation() {
        assertThat(credentials.canSearch("ada", KnowledgeBase.builtin(NOW))).isTrue();
        assertThat(credentials.canSearch("ada", base(KnowledgeAuthMode.NONE))).isTrue();
        assertThat(credentials.credential(base(KnowledgeAuthMode.NONE), "ada")).isEmpty();
    }
}
