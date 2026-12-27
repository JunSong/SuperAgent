package com.superagent.platform.sso;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.sso.SsoProviderDto;
import com.superagent.api.sso.SsoSettingsDto;
import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.auth.OAuthStateStore;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.IdentityNotLinkedException;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Signing in through an external identity provider. The company is chosen on the sign-in page; the handshake carries
 * a one-time, ten-minute state so a callback cannot be replayed or pointed at another company. The provider's subject
 * is then matched to the binding an administrator made — nothing is created or matched by phone or email, so a wrong
 * match cannot hand someone another person's account.
 */
@Service
public class SsoService {

    static final Duration STATE_TTL = Duration.ofMinutes(10);
    /** The order the login settings page shows the methods in. */
    private static final List<String> DISPLAY_ORDER = List.of("wecom", "feishu", "dingtalk", "oidc");
    static final String STATE_KIND = "sso";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private final List<SsoClient> clients;
    private final UserIdentityStore identities;
    private final UserStore users;
    private final CompanyStore companies;
    private AuditRecorder audit; // null in tests: nothing to record
    private org.springframework.context.ApplicationEventPublisher events; // null in tests: nobody told

    @Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private OAuthStateStore states; // null: in memory (tests)

    @Autowired(required = false)
    void setStates(OAuthStateStore states) {
        this.states = states;
    }

    record Pending(String companyId, String provider, String redirectUri, Instant expiresAt, String codeVerifier) {
    }

    /** Whose session the callback may make, and in which company. */
    public record SignedIn(String companyId, User user) {
    }

    public SsoService(List<SsoClient> clients, UserIdentityStore identities, UserStore users, CompanyStore companies) {
        this.clients = clients;
        this.identities = identities;
        this.users = users;
        this.companies = companies;
    }

    @Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    /** The methods this company turned on; an unknown or disabled one is simply absent. */
    public List<SsoProviderDto> providers(String companyId) {
        if (companyId == null || companyId.isBlank()) {
            return List.of();
        }
        return TenantContext.call(companyId, () -> clients.stream().filter(SsoClient::ready)
                .map(c -> new SsoProviderDto(c.provider(), c.label())).toList());
    }

    /** Every SSO method this company has and whether it can sign people in now (configured and switched on). */
    public List<SsoSettingsDto.Method> methods(String companyId) {
        if (companyId == null || companyId.isBlank() || clients == null) {
            return List.of();
        }
        return TenantContext.call(companyId, () -> clients.stream()
                .sorted(java.util.Comparator.comparingInt(c -> {
                    int at = DISPLAY_ORDER.indexOf(c.provider());
                    return at < 0 ? DISPLAY_ORDER.size() : at;
                }))
                .map(c -> new SsoSettingsDto.Method(c.provider(), c.label(), c.ready(),
                        !"oidc".equals(c.provider())))
                .toList());
    }

    /** @return where to send the browser */
    public String start(String companyId, String provider, String redirectUri) {
        SsoClient client = client(provider);
        Company company = companies.find(companyId)
                .filter(Company::enabled)
                .orElseThrow(() -> new IllegalArgumentException("组织不可用"));
        if (!TenantContext.call(company.id(), client::ready)) {
            throw new IllegalArgumentException("该登录方式未开启");
        }
        String state = UUID.randomUUID().toString().replace("-", "");
        String verifier = newVerifier();
        prune();
        Instant now = Instant.now();
        Pending p = new Pending(company.id(), client.provider(), redirectUri, now.plus(STATE_TTL), verifier);
        if (states != null) {
            states.save(new OAuthStateStore.State(state, STATE_KIND, company.id(), json(p), p.expiresAt(), now));
        } else {
            pending.put(state, p);
        }
        return client.authorizeUrl(redirectUri, state, challenge(verifier));
    }

    /** The company and the employee behind a completed handshake; refuses when nobody is linked to that identity. */
    public SignedIn callback(String provider, String state, String code) {
        Pending p = state == null || state.isBlank() ? null
                : states != null
                        ? states.take(STATE_KIND, state, Instant.now()).map(s -> decode(s.payload())).orElse(null)
                        : pending.remove(state);
        if (p == null || !p.provider().equals(provider) || p.expiresAt().isBefore(Instant.now())) {
            throw new IllegalArgumentException("登录请求已过期，请重试");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("身份提供方没有返回授权码");
        }
        return TenantContext.call(p.companyId(), () -> {
            SsoClient client = client(provider);
            SsoIdentity identity;
            try {
                identity = client.exchange(code, p.redirectUri(), p.codeVerifier());
            } catch (Exception e) {
                throw new IllegalStateException("身份提供方登录失败", e);
            }
            User user = identities.find(provider, identity.externalId())
                    .flatMap(binding -> users.findById(binding.userId()))
                    .orElseThrow(() -> new IdentityNotLinkedException(
                            "你的账号还没有和" + client.label() + "关联，请联系管理员绑定后再登录"));
            if (!user.enabled()) {
                throw new ForbiddenException("账号已停用，无法登录");
            }
            if (audit != null) {
                audit.record(user.id(), "auth.login", "user", user.id(), user.username(),
                        "method=sso-" + provider);
            }
            if (events != null && identity.groups() != null) {
                // What the identity provider vouches for at this sign-in becomes the person's groups from it.
                events.publishEvent(new com.superagent.core.user.SsoGroupsReported(p.companyId(), user.id(), provider,
                        identity.groups()));
            }
            return new SignedIn(p.companyId(), user);
        });
    }

    /** A fresh PKCE code verifier: 32 random bytes, base64url without padding (43 characters). */
    static String newVerifier() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The S256 challenge for a verifier: base64url(SHA-256(verifier)). */
    static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private SsoClient client(String provider) {
        return clients.stream().filter(c -> c.provider().equals(provider)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的登录方式：" + provider));
    }

    private void prune() {
        Instant now = Instant.now();
        if (states != null) {
            states.prune(now);
        } else {
            pending.values().removeIf(p -> p.expiresAt().isBefore(now));
        }
    }

    private String json(Pending p) {
        try {
            return json.writeValueAsString(p);
        } catch (Exception e) {
            throw new IllegalStateException("could not write the sign-in state", e);
        }
    }

    private Pending decode(String payload) {
        try {
            return json.readValue(payload, Pending.class);
        } catch (Exception e) {
            return null; // unreadable state: treated like a missing one
        }
    }
}
