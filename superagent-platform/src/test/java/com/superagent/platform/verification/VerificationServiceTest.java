package com.superagent.platform.verification;

import com.superagent.core.sms.SmsResult;
import com.superagent.core.verification.LoginPolicy;
import com.superagent.core.verification.VerificationCode;
import com.superagent.core.verification.VerificationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VerificationServiceTest {

    private static final String PHONE = "138 0013 8000";

    private static final class Memory implements VerificationStore {
        final List<VerificationCode> rows = new ArrayList<>();
        public void save(VerificationCode c) { rows.add(c); }
        public Optional<VerificationCode> latest(String phone) {
            return rows.stream().filter(r -> r.phone().equals(phone)).reduce((a, b) -> b);
        }
        public int countByPhoneSince(String p, Instant s) { return (int) rows.stream().filter(r -> r.phone().equals(p) && !r.createdAt().isBefore(s)).count(); }
        public int countByIpSince(String ip, Instant s) { return (int) rows.stream().filter(r -> r.ip().equals(ip) && !r.createdAt().isBefore(s)).count(); }
        public Optional<Instant> lockedUntil(String p, Instant now) {
            return rows.stream().filter(r -> r.phone().equals(p) && r.lockedUntil() != null && r.lockedUntil().isAfter(now)).map(VerificationCode::lockedUntil).findFirst();
        }
        public int recordFailure(String id, int lockAt, Instant until) {
            for (int i = 0; i < rows.size(); i++) {
                VerificationCode r = rows.get(i);
                if (r.id().equals(id)) {
                    int f = r.failures() + 1;
                    rows.set(i, new VerificationCode(r.id(), r.phone(), r.ip(), r.codeHash(), r.expiresAt(), r.used(), f, f >= lockAt ? until : r.lockedUntil(), r.createdAt()));
                    return f;
                }
            }
            return 0;
        }
        public void markUsed(String id) {
            rows.replaceAll(r -> r.id().equals(id) ? new VerificationCode(r.id(), r.phone(), r.ip(), r.codeHash(), r.expiresAt(), true, r.failures(), r.lockedUntil(), r.createdAt()) : r);
        }
        public int deleteCreatedBefore(Instant cutoff) { int n = rows.size(); rows.removeIf(r -> r.createdAt().isBefore(cutoff)); return n - rows.size(); }
    }

    private static final class Fixture {
        final Memory store = new Memory();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        final List<String> sent = new ArrayList<>();
        final ObjectProvider<LoginPolicy> noPolicy = new ObjectProvider<>() {
            public LoginPolicy getObject(Object... args) { return LoginPolicy.DEFAULTS; }
            public LoginPolicy getObject() { return LoginPolicy.DEFAULTS; }
            public LoginPolicy getIfAvailable() { return LoginPolicy.DEFAULTS; }
            public LoginPolicy getIfUnique() { return LoginPolicy.DEFAULTS; }
        };
        final VerificationService service = new VerificationService(store, noPolicy,
                new Clock() {
                    public ZoneOffset getZone() { return ZoneOffset.UTC; }
                    public Clock withZone(java.time.ZoneId z) { return this; }
                    public Instant instant() { return now; }
                });

        void issue(String ip) {
            service.issue(PHONE, ip, (phone, template, vars) -> { sent.add(vars.get("code")); return new SmsResult("m"); });
        }

        String code() { return sent.get(sent.size() - 1); }
    }

    @Test
    void codeWorksOnceAndStoresOnlyAHash() {
        Fixture f = new Fixture();
        f.issue("1.1.1.1");
        assertThat(f.code()).matches("\\d{6}");
        assertThat(f.store.rows.get(0).codeHash()).doesNotContain(f.code());
        assertThat(f.service.verify(PHONE, f.code())).isTrue();
        assertThat(f.service.verify(PHONE, f.code())).isFalse(); // used
    }

    @Test
    void expiredCodeIsInvalid() {
        Fixture f = new Fixture();
        f.issue("1.1.1.1");
        f.now = f.now.plus(Duration.ofMinutes(5)).plusSeconds(1);
        assertThat(f.service.verify(PHONE, f.code())).isFalse();
    }

    @Test
    void fiveWrongGuessesLockTheNumberForFifteenMinutes() {
        Fixture f = new Fixture();
        f.issue("1.1.1.1");
        for (int i = 0; i < 5; i++) {
            assertThat(f.service.verify(PHONE, "000000".equals(f.code()) ? "111111" : "000000")).isFalse();
        }
        assertThat(f.service.verify(PHONE, f.code())).isFalse(); // right code, but locked
        assertThatThrownBy(() -> { f.now = f.now.plusSeconds(61); f.issue("1.1.1.1"); }).isInstanceOf(VerificationRejectedException.class);
        f.now = f.now.plus(Duration.ofMinutes(16));
        f.issue("1.1.1.1");
        assertThat(f.service.verify(PHONE, f.code())).isTrue();
    }

    @Test
    void resendIntervalDailyLimitAndIpLimitBlock() {
        Fixture f = new Fixture();
        f.issue("1.1.1.1");
        f.now = f.now.plusSeconds(30);
        assertThatThrownBy(() -> f.issue("1.1.1.1")).hasMessageContaining("秒");
        for (int i = 0; i < 9; i++) {
            f.now = f.now.plusSeconds(61);
            f.issue("1.1.1.1");
        }
        f.now = f.now.plusSeconds(61);
        assertThatThrownBy(() -> f.issue("1.1.1.1")).hasMessageContaining("上限");

        Fixture g = new Fixture();
        for (int i = 0; i < 20; i++) {
            g.store.save(new VerificationCode("x" + i, "+8613900000" + String.format("%03d", i), "9.9.9.9", "h", g.now, false, 0, null, g.now));
        }
        assertThatThrownBy(() -> g.issue("9.9.9.9")).hasMessage("请稍后再试");
        g.issue("2.2.2.2");
        assertThat(g.service.purgeExpired()).isZero();
        g.now = g.now.plus(Duration.ofDays(3));
        assertThat(g.service.purgeExpired()).isEqualTo(21);
    }
}
