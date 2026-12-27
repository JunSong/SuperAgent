package com.superagent.web.auth;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.mfa.MfaEnrollmentDto;
import com.superagent.api.mfa.MfaRecoveryDto;
import com.superagent.api.mfa.MfaRequests;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.mfa.MfaService;
import com.superagent.platform.settings.AuditService;
import com.superagent.web.integration.AppUrl;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;

/**
 * The second step of a sign-in: a code from the authenticator app (or a recovery code). The password, phone code or
 * identity provider already proved who the person is; this turns that provisional state into a session.
 */
@RestController
@RequestMapping(ApiPaths.AUTH + "/mfa")
public class MfaLoginController {

    private final MfaService mfa;
    private final MfaAttempts attempts;
    private final MfaChallenges challenges;
    private final UserStore users;
    private final AuditService audit;
    private final SessionRegistry sessionRegistry;
    private final SessionDirectory sessions;
    private final AppUrl appUrl;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    public MfaLoginController(MfaService mfa, MfaAttempts attempts, MfaChallenges challenges, UserStore users,
                              AuditService audit, SessionRegistry sessionRegistry, SessionDirectory sessions,
                              AppUrl appUrl) {
        this.mfa = mfa;
        this.attempts = attempts;
        this.challenges = challenges;
        this.users = users;
        this.audit = audit;
        this.sessionRegistry = sessionRegistry;
        this.sessions = sessions;
        this.appUrl = appUrl;
    }

    /** Whether this browser is half-way through a sign-in, and who it is waiting for. */
    @GetMapping("/pending")
    public ApiResponse<Map<String, Object>> pending(HttpServletRequest request) {
        MfaChallenges.Pending pending = challenges.peek(request.getSession(false));
        return ApiResponse.ok(pending == null
                ? Map.of("pending", false)
                : Map.of("pending", true, "loginName", pending.loginName(), "method", pending.method(),
                "mode", pending.mode()));
    }

    /** The secret to add to an authenticator app, for a person the company requires a second factor from. */
    @PostMapping("/enroll")
    public ResponseEntity<ApiResponse<MfaEnrollmentDto>> enroll(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        MfaChallenges.Pending pending = challenges.peek(session);
        if (pending == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_expired", "验证已过期，请重新登录", null));
        }
        if (!MfaChallenges.ENROLL.equals(pending.mode())) {
            return ResponseEntity.badRequest()
                    .body(new ApiResponse<>("mfa_already", "两步验证已开启，请输入验证码", null));
        }
        if (attempts.locked(pending.companyId(), pending.userId())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new ApiResponse<>("mfa_locked", "尝试次数过多，请稍后再试", null));
        }
        MfaService.Enrollment enrollment = TenantContext.call(pending.companyId(),
                () -> mfa.start(pending.userId(), appUrl.base(request)));
        return ResponseEntity.ok(ApiResponse.ok(
                new MfaEnrollmentDto(enrollment.secret(), enrollment.otpauthUri())));
    }

    /** Confirms the new app and signs in; the recovery codes are shown here, once. */
    @PostMapping("/confirm-enroll")
    public ResponseEntity<ApiResponse<MfaRecoveryDto>> confirmEnroll(
            @RequestBody(required = false) MfaRequests.Code body, HttpServletRequest request,
            HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        MfaChallenges.Pending pending = challenges.peek(session);
        if (pending == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_expired", "验证已过期，请重新登录", null));
        }
        if (!MfaChallenges.ENROLL.equals(pending.mode())) {
            return ResponseEntity.badRequest()
                    .body(new ApiResponse<>("mfa_already", "两步验证已开启，请输入验证码", null));
        }
        if (attempts.locked(pending.companyId(), pending.userId())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new ApiResponse<>("mfa_locked", "尝试次数过多，请稍后再试", null));
        }
        Optional<User> found = TenantContext.call(pending.companyId(), () -> users.findById(pending.userId()));
        if (found.isEmpty() || !found.get().enabled()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_expired", "账号不可用，请重新登录", null));
        }
        java.util.List<String> codes;
        try {
            codes = TenantContext.call(pending.companyId(),
                    () -> mfa.confirm(pending.userId(), body == null ? null : body.code()));
        } catch (IllegalArgumentException e) {
            attempts.failed(pending.companyId(), pending.userId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_invalid", "验证码不正确", null));
        }
        attempts.succeeded(pending.companyId(), pending.userId());
        signIn(request, response, session, pending, found.get());
        return ResponseEntity.ok(ApiResponse.ok(new MfaRecoveryDto(codes)));
    }

    @PostMapping("/verify")
    public ResponseEntity<ApiResponse<Map<String, Object>>> verify(@RequestBody(required = false) MfaRequests.Code body,
                                                                    HttpServletRequest request,
                                                                    HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        MfaChallenges.Pending pending = challenges.peek(session);
        if (pending == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_expired", "验证已过期，请重新登录", null));
        }
        if (attempts.locked(pending.companyId(), pending.userId())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new ApiResponse<>("mfa_locked", "验证码错误次数过多，请稍后再试", null));
        }
        String code = body == null ? null : body.code();
        Optional<User> found = TenantContext.call(pending.companyId(), () -> users.findById(pending.userId()));
        boolean ok = found.filter(User::enabled).isPresent()
                && TenantContext.call(pending.companyId(), () -> mfa.verify(pending.userId(), code));
        if (!ok) {
            attempts.failed(pending.companyId(), pending.userId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>("mfa_invalid", "验证码不正确", null));
        }
        attempts.succeeded(pending.companyId(), pending.userId());
        User user = found.orElseThrow();
        signIn(request, response, session, pending, user);
        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "userId", user.id(),
                "username", user.username(),
                "loginMethod", pending.method())));
    }

    @PostMapping("/cancel")
    public ApiResponse<Void> cancel(HttpServletRequest request) {
        challenges.clear(request.getSession(false));
        return ApiResponse.empty();
    }

    private void signIn(HttpServletRequest request, HttpServletResponse response, HttpSession session,
                        MfaChallenges.Pending pending, User user) {
        TenantUser principal = TenantUser.of(user, pending.companyId());
        UsernamePasswordAuthenticationToken auth =
                UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        String previousId = session.getId();
        String sessionId = request.changeSessionId(); // the pre-sign-in ID must never become an authenticated one
        sessionRegistry.removeSessionInformation(previousId);
        session.setAttribute(AuthController.SESSION_LOGIN_METHOD, pending.method());
        sessionRegistry.registerNewSession(sessionId, principal);
        sessions.record(sessionId, user.id(), pending.companyId(), SessionDirectory.deviceOf(
                request.getHeader("User-Agent")), clientIp(request));
        contextRepository.saveContext(context, request, response);
        challenges.clear(session);
        TenantContext.run(pending.companyId(), () -> audit.recordLogin(user.id(), user.username(),
                pending.method(), true, "second factor"));
    }

    private static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).strip();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
