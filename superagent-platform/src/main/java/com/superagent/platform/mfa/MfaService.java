package com.superagent.platform.mfa;

import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.error.ConflictException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.mfa.Base32;
import com.superagent.core.mfa.MfaSetting;
import com.superagent.core.mfa.MfaStore;
import com.superagent.core.mfa.Totp;
import com.superagent.core.security.SecretCipher;
import com.superagent.api.ApiPaths;
import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.SettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Two-step verification with an authenticator app (TOTP). The secret is stored encrypted; recovery codes are stored
 * as hashes and each one stops working after it is used. Sign-in asks for a code only after the password, the phone
 * code or the identity provider has already proved who the person is.
 */
@Service
public class MfaService {

    public static final int RECOVERY_CODES = 10;
    private static final String ISSUER = "SuperAgent";

    private final MfaStore store;
    private final SecretCipher cipher;
    private final UserStore users;
    private AuditRecorder audit; // null in tests: nothing to record
    private SettingsService settings; // null in tests: issuer defaults to SuperAgent, no logo

    public MfaService(MfaStore store, SecretCipher cipher, UserStore users) {
        this.store = store;
        this.cipher = cipher;
        this.users = users;
    }

    @Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    @Autowired(required = false)
    void setSettings(SettingsService settings) {
        this.settings = settings;
    }

    public record Status(boolean enabled, boolean pending) {
    }

    public record Enrollment(String secret, String otpauthUri) {
    }

    public Status status(String userId) {
        return store.find(userId)
                .map(s -> new Status(s.enabled(), !s.enabled()))
                .orElseGet(() -> new Status(false, false));
    }

    public boolean enabled(String userId) {
        return store.find(userId).map(MfaSetting::enabled).orElse(false);
    }

    /** Starts an enrollment: a fresh secret the person adds to their app; not yet a second factor until confirmed. */
    public Enrollment start(String userId) {
        return start(userId, null);
    }

    /** {@code baseUrl} is how this request reached the server, used for the logo link when no public address is set. */
    public Enrollment start(String userId, String baseUrl) {
        User user = users.findById(userId).orElseThrow(() -> new NotFoundException("User not found: " + userId));
        MfaSetting current = store.find(userId).orElse(null);
        if (current != null && current.enabled()) {
            throw new ConflictException("两步验证已开启，请先关闭再重新绑定");
        }
        String secret = Totp.newSecret();
        store.save(new MfaSetting(userId, cipher.encrypt(secret), false, List.of(), Instant.now(), null));
        return new Enrollment(secret,
                Totp.otpauthUri(issuer(), user.username(), secret, logoUrl(baseUrl)));
    }

    /** The company name shown in the authenticator app; SuperAgent when the company has no name set. */
    private String issuer() {
        if (settings != null) {
            SystemSettingsDto s = settings.get();
            if (s.companyName() != null && !s.companyName().isBlank()) {
                return s.companyName().strip();
            }
            if (s.companyShortName() != null && !s.companyShortName().isBlank()) {
                return s.companyShortName().strip();
            }
        }
        return ISSUER;
    }

    /** A publicly reachable logo URL for the authenticator app; null when no base address is known. */
    private String logoUrl(String baseUrl) {
        String base = settings == null ? null : settings.publicUrl();
        if (base == null || base.isBlank()) {
            base = baseUrl;
        }
        if (base == null || base.isBlank()) {
            return null;
        }
        base = base.strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + ApiPaths.BRANDING_LOGO;
    }

    /** Confirms with a code from the app and returns the recovery codes — shown once, only their hashes are kept. */
    public List<String> confirm(String userId, String code) {
        return confirm(userId, code, Instant.now());
    }

    public List<String> confirm(String userId, String code, Instant now) {
        MfaSetting setting = store.find(userId)
                .orElseThrow(() -> new IllegalArgumentException("请先获取绑定密钥"));
        if (setting.enabled()) {
            throw new ConflictException("两步验证已开启");
        }
        long counter = Totp.matchedCounter(cipher.decrypt(setting.secretCipher()), code, now);
        if (counter < 0) {
            throw new IllegalArgumentException("验证码不正确");
        }
        List<String> plain = recoveryCodes();
        store.save(setting.confirmed(now, plain.stream().map(MfaService::hash).toList(), counter));
        record(userId, "mfa.enable", "recovery=" + plain.size());
        return plain;
    }

    /** A TOTP code, or one unused recovery code (which is then spent). */
    public boolean verify(String userId, String code) {
        return verify(userId, code, Instant.now());
    }

    public boolean verify(String userId, String code, Instant now) {
        MfaSetting setting = store.find(userId).orElse(null);
        if (setting == null || !setting.enabled()) {
            return false;
        }
        long counter = Totp.matchedCounter(cipher.decrypt(setting.secretCipher()), code, now);
        if (counter >= 0) {
            Long last = setting.lastCounter();
            if (last != null && counter <= last) {
                return false; // the same (or an older) code was already used
            }
            store.save(setting.accepted(counter));
            return true;
        }
        String candidate = hash(code);
        if (candidate.isEmpty() || setting.recoveryHashes().stream().noneMatch(h -> same(h, candidate))) {
            return false;
        }
        store.save(setting.withRecoveryHashes(
                setting.recoveryHashes().stream().filter(h -> !same(h, candidate)).toList()));
        return true;
    }

    public void disable(String userId, String code) {
        disable(userId, code, Instant.now());
    }

    public void disable(String userId, String code, Instant now) {
        if (!verify(userId, code, now)) {
            throw new IllegalArgumentException("验证码不正确");
        }
        store.delete(userId);
        record(userId, "mfa.disable", null);
    }

    private void record(String userId, String action, String detail) {
        if (audit != null) {
            audit.record(userId, action, "user", userId, null, detail);
        }
    }

    private static List<String> recoveryCodes() {
        SecureRandom random = new SecureRandom();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            byte[] bytes = new byte[5];
            random.nextBytes(bytes);
            String raw = Base32.encode(bytes);
            out.add(raw.substring(0, 4) + "-" + raw.substring(4, 8));
        }
        return out;
    }

    /** Dash- and space-insensitive, upper-case: what the person types and what was hashed agree. */
    private static String normalize(String code) {
        return code == null ? "" : code.replace("-", "").replace(" ", "").strip().toUpperCase(Locale.ROOT);
    }

    private static String hash(String code) {
        String normalized = normalize(code);
        if (normalized.isEmpty()) {
            return "";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
