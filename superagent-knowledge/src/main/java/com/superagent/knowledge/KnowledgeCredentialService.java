package com.superagent.knowledge;

import com.superagent.core.knowledge.KnowledgeAuthMode;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseAuth;
import com.superagent.core.knowledge.KnowledgeBaseKind;
import com.superagent.core.knowledge.KnowledgeBaseStore;
import com.superagent.core.security.SecretCipher;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

/**
 * Per-person authorisation for external knowledge bases. Each person's key is encrypted before it is stored; a search
 * uses only that person's credential (never a shared one) when the base asks for authorisation. Missing, revoked or
 * expired authorisation means {@code needs_auth}, not a fallback.
 */
@Service
public class KnowledgeCredentialService {

    private final KnowledgeBaseStore store;
    private final SecretCipher cipher;
    private final KnowledgeOAuthService oauth;
    private final KnowledgeAdapters adapters;
    private KnowledgeMcpConnectors mcpConnectors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMcpConnectors(KnowledgeMcpConnectors mcpConnectors) {
        this.mcpConnectors = mcpConnectors;
    }

    public KnowledgeCredentialService(KnowledgeBaseStore store, SecretCipher cipher, KnowledgeOAuthService oauth,
                                      KnowledgeAdapters adapters) {
        this.store = store;
        this.cipher = cipher;
        this.oauth = oauth;
        this.adapters = adapters;
    }

    /** Built-in and public bases need no authorisation; everything else needs a live one for this person. */
    public boolean canSearch(String owner, KnowledgeBase base) {
        if (base.kind() == KnowledgeBaseKind.BUILTIN || base.authMode() == KnowledgeAuthMode.NONE) {
            return true;
        }
        if (base.authMode() == KnowledgeAuthMode.CONNECTOR) {
            return connectorAuthorised(base, owner);
        }
        return credential(base, owner).isPresent();
    }

    /** The person's decrypted credential; empty when missing, revoked, expired or unreadable. */
    public Optional<String> credential(KnowledgeBase base, String owner) {
        if (base.authMode() == KnowledgeAuthMode.NONE || base.authMode() == KnowledgeAuthMode.CONNECTOR) {
            return Optional.empty();
        }
        KnowledgeBaseAuth auth = store.auth(base.id(), owner).orElse(null);
        if (auth == null || !KnowledgeBaseAuth.OK.equals(auth.status())
                || auth.credentialRef() == null || auth.credentialRef().isBlank()) {
            return Optional.empty();
        }
        if (base.authMode() == KnowledgeAuthMode.OAUTH) {
            return oauth.accessToken(base, auth); // renewed first when about to expire
        }
        if (auth.expiresAt() != null && !auth.expiresAt().isAfter(Instant.now())) {
            return Optional.empty();
        }
        try {
            return Optional.of(cipher.decrypt(auth.credentialRef()));
        } catch (RuntimeException e) {
            return Optional.empty(); // a lost or rotated key is not an authorisation
        }
    }

    /** Stores this person's key, encrypted; the plain value never reaches the database. */
    public KnowledgeBaseAuth authorize(KnowledgeBase base, String owner, String token, Instant expiresAt) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("需要填写这个知识库的 Key");
        }
        KnowledgeBaseAuth auth = new KnowledgeBaseAuth(base.id(), owner, KnowledgeBaseAuth.OK,
                cipher.encrypt(token.strip()), Instant.now(), expiresAt);
        store.saveAuth(auth);
        return auth;
    }

    /** Takes the authorisation away; the base disappears from this person's searches until they authorise again. */
    public void revoke(KnowledgeBase base, String owner) {
        store.saveAuth(new KnowledgeBaseAuth(base.id(), owner, KnowledgeBaseAuth.REVOKED, null, Instant.now(), null));
    }

    /** The status the UI shows: stored, expired, or needs_auth when there is no row. */
    public String status(KnowledgeBase base, String owner) {
        if (base.kind() == KnowledgeBaseKind.BUILTIN || base.authMode() == KnowledgeAuthMode.NONE) {
            return KnowledgeBaseAuth.OK;
        }
        if (base.authMode() == KnowledgeAuthMode.CONNECTOR) {
            return connectorAuthorised(base, owner) ? KnowledgeBaseAuth.OK : KnowledgeBaseAuth.NEEDS_AUTH;
        }
        KnowledgeBaseAuth auth = store.auth(base.id(), owner).orElse(null);
        if (auth == null) {
            return KnowledgeBaseAuth.NEEDS_AUTH;
        }
        boolean ranOut = auth.expiresAt() != null && !auth.expiresAt().isAfter(Instant.now());
        if (ranOut && !(KnowledgeBaseAuth.OK.equals(auth.status()) && KnowledgeOAuthService.renewable(auth))) {
            return KnowledgeBaseAuth.EXPIRED; // an OAuth token with a refresh token is renewed on the next search
        }
        return auth.status();
    }

    /**
     * A base over a connector: an adapter's connector authorisation, or (an MCP base) the person's own authorisation
     * of that server on the MCP list — nothing stored here.
     */
    private boolean connectorAuthorised(KnowledgeBase base, String owner) {
        String connectorId = KnowledgeMcpConnectors.idOf(base.config());
        if (connectorId != null) {
            return mcpConnectors != null && mcpConnectors.authorised(connectorId, owner);
        }
        return adapters.of(base).map(a -> a.authorised(owner)).orElse(false);
    }
}
