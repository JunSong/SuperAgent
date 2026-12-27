package com.superagent.platform.mfa;

import com.superagent.core.mfa.MfaSetting;
import com.superagent.core.mfa.MfaStore;
import com.superagent.core.mfa.Totp;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.SettingsService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two-step verification: enroll, confirm, one code per step, recovery codes once, and a code to turn it off. */
class MfaServiceTest {

    private static final Instant T0 = Instant.ofEpochSecond(1_700_000_000L);
    private static final long STEP = T0.getEpochSecond() / 30;

    private final Map<String, MfaSetting> rows = new LinkedHashMap<>();
    private final MfaService service = new MfaService(new FakeStore(), cipher(), new FakeUsers());

    private static SecretCipher cipher() {
        return new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]), "/tmp/unused");
    }

    @Test
    void anAppIsEnrolledThenConfirmedWithItsCode() {
        MfaService.Enrollment enrollment = service.start("u1");
        assertThat(enrollment.secret()).isNotBlank();
        assertThat(enrollment.otpauthUri()).contains("secret=" + enrollment.secret());
        assertThat(service.status("u1").pending()).isTrue();
        assertThat(service.enabled("u1")).isFalse();

        List<String> recovery = service.confirm("u1", Totp.code(enrollment.secret(), STEP), T0);
        assertThat(recovery).hasSize(MfaService.RECOVERY_CODES);
        assertThat(service.enabled("u1")).isTrue();
        assertThat(rows.get("u1").secretCipher()).doesNotContain(enrollment.secret()); // only the ciphertext is kept

        // The code that confirmed the app is spent: it cannot be replayed for a sign-in, the next step can.
        assertThat(service.verify("u1", Totp.code(enrollment.secret(), STEP), T0)).isFalse();
        assertThat(service.verify("u1", Totp.code(enrollment.secret(), STEP + 1), T0)).isTrue();
        assertThat(service.verify("u1", notACode(enrollment.secret(), STEP), T0)).isFalse();
    }

    @Test
    void theAppShowsTheCompanyNameAndLogo() {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get()).thenReturn(new SystemSettingsDto(null, "Acme", "AC", null));
        when(settings.publicUrl()).thenReturn("https://ai.acme.com/");
        MfaService branded = new MfaService(new FakeStore(), cipher(), new FakeUsers());
        branded.setSettings(settings);

        MfaService.Enrollment enrollment = branded.start("u1");

        assertThat(enrollment.otpauthUri()).contains("otpauth://totp/Acme%3Aada")
                .contains("issuer=Acme")
                .contains("image=https%3A%2F%2Fai.acme.com%2Fapi%2Fv1%2Fbranding%2Flogo");
    }

    @Test
    void aRecoveryCodeWorksOnce() {
        MfaService.Enrollment enrollment = service.start("u1");
        List<String> recovery = service.confirm("u1", Totp.code(enrollment.secret(), STEP), T0);

        assertThat(service.verify("u1", recovery.getFirst(), T0)).isTrue();
        assertThat(service.verify("u1", recovery.getFirst(), T0)).isFalse();
    }

    @Test
    void aCodeTurnsItOff() {
        MfaService.Enrollment enrollment = service.start("u1");
        service.confirm("u1", Totp.code(enrollment.secret(), STEP), T0);

        assertThatThrownBy(() -> service.disable("u1", notACode(enrollment.secret(), STEP), T0))
                .isInstanceOf(IllegalArgumentException.class);
        service.disable("u1", Totp.code(enrollment.secret(), STEP + 1), T0);
        assertThat(service.enabled("u1")).isFalse();
        assertThat(rows).isEmpty();
    }

    @Test
    void startingAgainIsRefusedWhileOn() {
        MfaService.Enrollment enrollment = service.start("u1");
        service.confirm("u1", Totp.code(enrollment.secret(), STEP), T0);

        assertThatThrownBy(() -> service.start("u1"))
                .isInstanceOf(com.superagent.core.error.ConflictException.class);
    }

    /** A six-digit code that cannot match any step the verifier looks at. */
    private static String notACode(String secret, long step) {
        for (int i = 0; i < 1_000_000; i++) {
            String candidate = String.format("%06d", i);
            if (!candidate.equals(Totp.code(secret, step - 1))
                    && !candidate.equals(Totp.code(secret, step))
                    && !candidate.equals(Totp.code(secret, step + 1))) {
                return candidate;
            }
        }
        throw new IllegalStateException("no unused code");
    }

    private final class FakeStore implements MfaStore {
        @Override public Optional<MfaSetting> find(String userId) { return Optional.ofNullable(rows.get(userId)); }
        @Override public MfaSetting save(MfaSetting setting) { rows.put(setting.userId(), setting); return setting; }
        @Override public void delete(String userId) { rows.remove(userId); }
    }

    private final class FakeUsers implements UserStore {
        @Override public List<User> listUsers() { return List.of(); }
        @Override public Optional<User> findById(String id) {
            return "u1".equals(id)
                    ? Optional.of(new User("u1", "ada", "Ada", Set.of("USER"), true, null, null, null,
                    UserSource.LOCAL, Instant.now(), Instant.now()))
                    : Optional.empty();
        }
        @Override public Optional<User> findByUsername(String username) { return Optional.empty(); }
        @Override public Optional<User> findByPhone(String phone) { return Optional.empty(); }
        @Override public Optional<User> findByExternalId(String externalId) { return Optional.empty(); }
        @Override public User save(User user) { return user; }
        @Override public void delete(String id) { }
    }
}
