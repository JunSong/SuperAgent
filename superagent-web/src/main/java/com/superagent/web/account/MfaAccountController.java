package com.superagent.web.account;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.mfa.MfaEnrollmentDto;
import com.superagent.api.mfa.MfaRecoveryDto;
import com.superagent.api.mfa.MfaRequests;
import com.superagent.api.mfa.MfaStatusDto;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.mfa.MfaService;
import com.superagent.platform.settings.LoginSettingsService;
import com.superagent.web.auth.MfaAttempts;
import com.superagent.web.integration.AppUrl;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in person's own second factor: turn it on with an authenticator app, or off with a code. */
@RestController
public class MfaAccountController {

    private final MfaService mfa;
    private final MfaAttempts attempts;
    private final LoginSettingsService loginSettings;
    private final AppUrl appUrl;

    public MfaAccountController(MfaService mfa, MfaAttempts attempts, LoginSettingsService loginSettings,
                                AppUrl appUrl) {
        this.mfa = mfa;
        this.attempts = attempts;
        this.loginSettings = loginSettings;
        this.appUrl = appUrl;
    }

    @GetMapping(ApiPaths.ACCOUNT + "/mfa")
    public ApiResponse<MfaStatusDto> status(Authentication auth) {
        MfaService.Status status = mfa.status(auth.getName());
        return ApiResponse.ok(new MfaStatusDto(status.enabled(), status.pending(), required()));
    }

    /** The company's policy: when on, nobody may turn their second factor off from here. */
    private boolean required() {
        return loginSettings != null && loginSettings.mfaForced();
    }

    /** A fresh secret; nothing counts until it is confirmed with a code from the app. */
    @PostMapping(ApiPaths.ACCOUNT + "/mfa/start")
    public ApiResponse<MfaEnrollmentDto> start(Authentication auth, HttpServletRequest request) {
        MfaService.Enrollment enrollment = mfa.start(auth.getName(), appUrl.base(request));
        return ApiResponse.ok(new MfaEnrollmentDto(enrollment.secret(), enrollment.otpauthUri()));
    }

    /** Confirms the app and returns the recovery codes — the only time they are shown. */
    @PostMapping(ApiPaths.ACCOUNT + "/mfa/confirm")
    public ApiResponse<MfaRecoveryDto> confirm(@RequestBody(required = false) MfaRequests.Code request,
                                               Authentication auth) {
        requireNotLocked(auth);
        try {
            MfaRecoveryDto recovery = new MfaRecoveryDto(
                    mfa.confirm(auth.getName(), request == null ? null : request.code()));
            attempts.succeeded(TenantContext.require(), auth.getName());
            return ApiResponse.ok(recovery);
        } catch (IllegalArgumentException e) {
            attempts.failed(TenantContext.require(), auth.getName());
            throw e;
        }
    }

    @PostMapping(ApiPaths.ACCOUNT + "/mfa/disable")
    public ApiResponse<Void> disable(@RequestBody(required = false) MfaRequests.Code request,
                                     Authentication auth) {
        if (required()) {
            throw new ForbiddenException("公司要求所有人开启两步验证，不能关闭");
        }
        requireNotLocked(auth);
        try {
            mfa.disable(auth.getName(), request == null ? null : request.code());
            attempts.succeeded(TenantContext.require(), auth.getName());
        } catch (IllegalArgumentException e) {
            attempts.failed(TenantContext.require(), auth.getName());
            throw e;
        }
        return ApiResponse.empty();
    }

    private void requireNotLocked(Authentication auth) {
        if (attempts.locked(TenantContext.require(), auth.getName())) {
            throw new ForbiddenException("验证码错误次数过多，请稍后再试");
        }
    }
}
