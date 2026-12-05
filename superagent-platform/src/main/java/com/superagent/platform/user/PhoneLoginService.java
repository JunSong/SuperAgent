package com.superagent.platform.user;

import com.superagent.core.error.ForbiddenException;
import com.superagent.core.sms.SmsResult;
import com.superagent.core.sms.SmsSender;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.PhoneNumbers;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.core.verification.VerificationCode;
import com.superagent.core.verification.VerificationStore;
import com.superagent.platform.settings.LoginSettingsService;
import com.superagent.platform.sms.SmsService;
import com.superagent.platform.verification.VerificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Phone verification-code sign-in across companies. Phone numbers are globally unique, so a number identifies both
 * the employee and their company.
 */
@Service
public class PhoneLoginService {

    private static final Logger log = LoggerFactory.getLogger(PhoneLoginService.class);

    public static final String CODE_SENT_MESSAGE = "如果这个号码已注册，验证码已发送";
    public static final String METHOD_PASSWORD = "password";
    public static final String METHOD_PHONE = "phone";
    private static final int MAX_FAILURES = 5;

    private final UserStore users;
    private final CompanyStore companies;
    private final LoginSettingsService loginSettings;
    private final VerificationService verificationService;
    private final VerificationStore verificationStore;
    private final SmsService smsService;
    private final Clock clock;

    @Autowired
    public PhoneLoginService(
            UserStore users,
            CompanyStore companies,
            LoginSettingsService loginSettings,
            VerificationService verificationService,
            VerificationStore verificationStore,
            SmsService smsService) {
        this(users, companies, loginSettings, verificationService, verificationStore, smsService, Clock.systemUTC());
    }

    public PhoneLoginService(
            UserStore users,
            CompanyStore companies,
            LoginSettingsService loginSettings,
            VerificationService verificationService,
            VerificationStore verificationStore,
            SmsService smsService,
            Clock clock) {
        this.users = users;
        this.companies = companies;
        this.loginSettings = loginSettings;
        this.verificationService = verificationService;
        this.verificationStore = verificationStore;
        this.smsService = smsService;
        this.clock = clock;
    }

    /**
     * Issues a verification code. When the phone number is unknown or its owner is disabled, returns the exact same
     * message without sending an SMS so callers cannot enumerate registered numbers.
     */
    public String sendCode(String rawPhone, String ip) {
        String phone = PhoneNumbers.normalize(rawPhone);
        Optional<UserStore.PhoneAccount> found = users.findByPhoneGlobal(phone);
        if (found.isEmpty()) {
            checkGlobalPhoneSwitchWhenNoUser();
            log.info("phone code requested for unregistered number {}, ignoring without sending", phone);
            return CODE_SENT_MESSAGE;
        }
        UserStore.PhoneAccount account = found.get();
        String companyId = account.companyId();
        User user = account.user();
        if (!isCompanyEnabled(companyId)) {
            log.info("phone code requested for number {} in disabled company {}, ignoring", phone, companyId);
            return CODE_SENT_MESSAGE;
        }
        TenantContext.run(companyId, () -> {
            if (!loginSettings.phoneEnabled()) {
                throw new ForbiddenException("当前未开启手机验证码登录");
            }
            if (!user.enabled()) {
                log.info("phone code requested for disabled user {} ({}) in company {}, ignoring",
                        user.username(), phone, companyId);
                return;
            }
            SmsSender sender = smsService.config().isPresent()
                    ? smsService
                    : (p, tpl, vars) -> {
                        log.info("SMS credentials not configured for company {}; code generated for {}", companyId, p);
                        return new SmsResult("local-noop");
                    };
            verificationService.issue(phone, ip == null || ip.isBlank() ? "unknown" : ip, sender);
        });
        return CODE_SENT_MESSAGE;
    }

    /**
     * Verifies a phone + code and returns the authenticated company and user. Distinct failure reasons are surfaced
     * as {@link IllegalArgumentException} or {@link ForbiddenException}.
     */
    public UserStore.PhoneAccount verifyAndLogin(String rawPhone, String rawCode) {
        String phone = PhoneNumbers.normalize(rawPhone);
        String code = rawCode == null ? "" : rawCode.strip();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("请输入验证码");
        }

        Instant now = clock.instant();
        if (verificationStore.lockedUntil(phone, now).isPresent()) {
            throw new ForbiddenException("该手机号已被锁定，请稍后再试");
        }

        Optional<UserStore.PhoneAccount> found = users.findByPhoneGlobal(phone);
        VerificationCode latest = verificationStore.latest(phone).orElse(null);
        if (latest == null) {
            if (found.isPresent() && !found.get().user().enabled()) {
                throw new ForbiddenException("账号已停用，无法登录");
            }
            throw new IllegalArgumentException("验证码错误");
        }
        if (latest.failures() >= MAX_FAILURES) {
            throw new ForbiddenException("验证码错误次数超限，请重新获取");
        }
        if (latest.used() || !latest.expiresAt().isAfter(now)) {
            throw new IllegalArgumentException("验证码已过期，请重新获取");
        }

        boolean matched = verificationService.verify(phone, code);
        if (!matched) {
            if (verificationStore.lockedUntil(phone, now).isPresent()) {
                throw new ForbiddenException("验证码错误次数超限，该手机号已被锁定");
            }
            VerificationCode after = verificationStore.latest(phone).orElse(null);
            if (after != null && after.failures() >= MAX_FAILURES) {
                throw new ForbiddenException("验证码错误次数超限，该手机号已被锁定");
            }
            throw new IllegalArgumentException("验证码错误");
        }

        if (found.isEmpty()) {
            throw new ForbiddenException("账号不存在或未授权");
        }
        UserStore.PhoneAccount account = found.get();
        String companyId = account.companyId();
        User user = account.user();
        if (!isCompanyEnabled(companyId)) {
            throw new ForbiddenException("组织已停用，无法登录");
        }
        if (!user.enabled()) {
            throw new ForbiddenException("账号已停用，无法登录");
        }
        boolean phoneAllowed = TenantContext.call(companyId, loginSettings::phoneEnabled);
        if (!phoneAllowed) {
            throw new ForbiddenException("当前未开启手机验证码登录");
        }
        TenantContext.run(companyId, () -> users.recordLastLoginMethod(user.id(), METHOD_PHONE));
        return account;
    }

    private void checkGlobalPhoneSwitchWhenNoUser() {
        Optional<String> current = TenantContext.current();
        if (current.isPresent()) {
            if (!loginSettings.phoneEnabled()) {
                throw new ForbiddenException("当前未开启手机验证码登录");
            }
            return;
        }
        var allCompanies = companies.list();
        if (!allCompanies.isEmpty()) {
            boolean anyPhoneEnabled = allCompanies.stream()
                    .filter(Company::enabled)
                    .anyMatch(c -> TenantContext.call(c.id(), loginSettings::phoneEnabled));
            if (!anyPhoneEnabled) {
                throw new ForbiddenException("当前未开启手机验证码登录");
            }
        } else if (! TenantContext.call(Company.DEFAULT_ID, loginSettings::phoneEnabled)) {
            throw new ForbiddenException("当前未开启手机验证码登录");
        }
    }

    private boolean isCompanyEnabled(String companyId) {
        return companies.find(companyId).map(Company::enabled).orElse(true);
    }
}
