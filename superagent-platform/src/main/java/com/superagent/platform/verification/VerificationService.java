package com.superagent.platform.verification;

import com.superagent.core.sms.SmsSender;
import com.superagent.core.user.PhoneNumbers;
import com.superagent.core.verification.LoginPolicy;
import com.superagent.core.verification.VerificationCode;
import com.superagent.core.verification.VerificationStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sign-in codes: issued by SMS, checked once. Runs before anyone is signed in, so it knows no company; the caller
 * (which finds the person's company from the phone number) passes in that company's {@link SmsSender}.
 */
@Service
public class VerificationService {

    static final int IP_HOURLY_LIMIT = 20;
    static final int MAX_FAILURES = 5;
    static final Duration LOCK = Duration.ofMinutes(15);
    private static final String TRY_LATER = "请稍后再试";

    private final VerificationStore store;
    private final ObjectProvider<LoginPolicy> policy;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private ScheduledExecutorService cleaner;

    @Autowired
    public VerificationService(VerificationStore store, ObjectProvider<LoginPolicy> policy) {
        this(store, policy, Clock.systemUTC());
    }

    VerificationService(VerificationStore store, ObjectProvider<LoginPolicy> policy, Clock clock) {
        this.store = store;
        this.policy = policy;
        this.clock = clock;
    }

    /** Sends a new code to the phone, unless a limit says otherwise. The record is kept even when the send fails, so failures still count. */
    public void issue(String rawPhone, String ip, SmsSender sender) {
        String phone = PhoneNumbers.normalize(rawPhone);
        LoginPolicy rules = policy.getIfAvailable(() -> LoginPolicy.DEFAULTS);
        Instant now = clock.instant();
        if (store.lockedUntil(phone, now).isPresent() || store.countByIpSince(ip, now.minus(Duration.ofHours(1))) >= IP_HOURLY_LIMIT) {
            throw new VerificationRejectedException(TRY_LATER);
        }
        store.latest(phone).ifPresent(last -> {
            Duration wait = Duration.between(now, last.createdAt().plus(rules.resendInterval()));
            if (!wait.isNegative() && !wait.isZero()) {
                throw new VerificationRejectedException("发送太频繁，请 " + (wait.toSeconds() + 1) + " 秒后再试");
            }
        });
        if (store.countByPhoneSince(phone, now.minus(Duration.ofDays(1))) >= rules.dailyLimit()) {
            throw new VerificationRejectedException("该手机号今日获取验证码次数已达上限");
        }
        String code = String.format("%06d", random.nextInt(1_000_000));
        store.save(new VerificationCode(UUID.randomUUID().toString(), phone, ip, hash(phone, code),
                now.plus(rules.codeTtl()), false, 0, null, now));
        sender.send(phone, SmsSender.LOGIN_CODE, Map.of("code", code));
    }

    /** True once, for the latest code if it is right, unused and unexpired; wrong guesses count towards locking the number. */
    public boolean verify(String rawPhone, String code) {
        String phone;
        try {
            phone = PhoneNumbers.normalize(rawPhone);
        } catch (IllegalArgumentException badNumber) {
            return false;
        }
        Instant now = clock.instant();
        if (code == null || store.lockedUntil(phone, now).isPresent()) {
            return false;
        }
        VerificationCode latest = store.latest(phone).orElse(null);
        if (latest == null || latest.used() || latest.failures() >= MAX_FAILURES || !latest.expiresAt().isAfter(now)) {
            return false;
        }
        if (MessageDigest.isEqual(hash(phone, code).getBytes(StandardCharsets.UTF_8), latest.codeHash().getBytes(StandardCharsets.UTF_8))) {
            store.markUsed(latest.id());
            return true;
        }
        store.recordFailure(latest.id(), MAX_FAILURES, now.plus(LOCK));
        return false;
    }

    /** Keeps two days: the daily limit looks back one. */
    public int purgeExpired() {
        return store.deleteCreatedBefore(clock.instant().minus(Duration.ofDays(2)));
    }

    @PostConstruct
    void startCleaning() {
        cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "verification-cleaner");
            t.setDaemon(true);
            return t;
        });
        cleaner.scheduleWithFixedDelay(this::purgeExpired, 1, 60, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stopCleaning() {
        if (cleaner != null) {
            cleaner.shutdownNow();
        }
    }

    private static String hash(String phone, String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((phone + ":" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
