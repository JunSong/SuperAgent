package com.superagent.platform.user;

import com.superagent.api.user.SaveUserIdentityRequest;
import com.superagent.api.user.UserIdentityDto;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.user.IdentityAlreadyBoundException;
import com.superagent.core.user.IdentityNotLinkedException;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserStore;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The link between an external sign-in identity (WeCom user id, OIDC subject or email) and an employee. Sign-in
 * resolves through here and refuses when nothing is linked; it never provisions an account. Administrators manage the
 * links from the user page.
 */
@Service
public class UserIdentityService {

    private static final Map<String, String> PROVIDER_LABELS = Map.of(
            "wecom", "企业微信",
            "oidc", "OIDC",
            "saml", "SAML");

    private final UserIdentityStore identities;
    private final UserStore users;

    public UserIdentityService(UserIdentityStore identities, UserStore users) {
        this.identities = identities;
        this.users = users;
    }

    public List<UserIdentityDto> list(String userId) {
        requireEmployee(userId);
        return identities.listByUser(userId).stream().map(UserIdentityService::toDto).toList();
    }

    public UserIdentityDto bind(String userId, SaveUserIdentityRequest request) {
        requireEmployee(userId);
        String provider = provider(request.provider());
        String externalId = externalId(request.externalId());
        String displayName = blankToNull(request.displayName());
        if (displayName != null && displayName.length() > 255) {
            throw new IllegalArgumentException("显示名不能超过 255 个字符");
        }

        identities.find(provider, externalId).ifPresent(existing -> {
            if (existing.userId().equals(userId)) {
                throw new IdentityAlreadyBoundException("该员工已经绑定这个外部身份");
            }
            throw new IdentityAlreadyBoundException("这个外部身份已绑定给其他员工，请先解绑");
        });
        boolean providerTaken = identities.listByUser(userId).stream()
                .anyMatch(i -> i.provider().equals(provider));
        if (providerTaken) {
            throw new IdentityAlreadyBoundException("该员工在" + label(provider) + "下已经绑定了一个身份，请先解绑");
        }

        Instant now = Instant.now();
        UserIdentity identity = new UserIdentity(userId, provider, externalId, displayName, now, now);
        identities.save(identity);
        return toDto(identity);
    }

    public void unbind(String userId, String provider) {
        requireEmployee(userId);
        if (!identities.delete(userId, provider(provider))) {
            throw new NotFoundException("该员工没有绑定这个外部身份");
        }
    }

    /** The employee an external identity belongs to, or empty when no one in the company is linked to it. */
    public Optional<User> findUser(String provider, String externalId) {
        String rawProvider = provider == null ? "" : provider.trim();
        String rawExternal = externalId == null ? "" : externalId.trim();
        if (rawProvider.isEmpty() || rawExternal.isEmpty()) {
            return Optional.empty();
        }
        return identities.find(rawProvider.toLowerCase(Locale.ROOT), rawExternal)
                .flatMap(identity -> users.findById(identity.userId()));
    }

    /**
     * The employee an external identity belongs to. Refuses rather than creating a user when nothing is linked: an
     * SSO login that succeeds externally must still correspond to someone here.
     */
    public User requireUser(String provider, String externalId) {
        return findUser(provider, externalId)
                .orElseThrow(() -> new IdentityNotLinkedException("你的账号还没有和 "
                        + label(provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT)) + " 关联，请联系管理员"));
    }

    private User requireEmployee(String userId) {
        return users.findById(userId).orElseThrow(() -> new UserNotFoundException(userId));
    }

    private static UserIdentityDto toDto(UserIdentity identity) {
        return new UserIdentityDto(identity.userId(), identity.provider(), identity.externalId(),
                identity.displayName(), identity.createdAt());
    }

    private static String provider(String raw) {
        String provider = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (provider.isEmpty()) {
            throw new IllegalArgumentException("外部身份服务商不能为空");
        }
        if (provider.length() > 32) {
            throw new IllegalArgumentException("外部身份服务商不能超过 32 个字符");
        }
        return provider;
    }

    private static String externalId(String raw) {
        String externalId = raw == null ? "" : raw.trim();
        if (externalId.isEmpty()) {
            throw new IllegalArgumentException("外部标识不能为空");
        }
        if (externalId.length() > 255) {
            throw new IllegalArgumentException("外部标识不能超过 255 个字符");
        }
        return externalId;
    }

    private static String label(String provider) {
        return PROVIDER_LABELS.getOrDefault(provider, provider);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}