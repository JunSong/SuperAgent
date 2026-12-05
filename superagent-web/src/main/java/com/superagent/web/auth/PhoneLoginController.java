package com.superagent.web.auth;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.auth.LoginOptionsDto;
import com.superagent.api.auth.PhoneCodeRequest;
import com.superagent.api.auth.PhoneLoginRequest;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.LoginSettingsService;
import com.superagent.platform.tenant.CompanyService;
import com.superagent.platform.user.PhoneLoginService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Phone verification-code sign-in and public login-option discovery for the sign-in page.
 */
@RestController
public class PhoneLoginController {

    private final PhoneLoginService phoneLogin;
    private final LoginSettingsService loginSettings;
    private final CompanyService companies;
    private final CompanyStore companyStore;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    public PhoneLoginController(
            PhoneLoginService phoneLogin,
            LoginSettingsService loginSettings,
            CompanyService companies,
            CompanyStore companyStore) {
        this.phoneLogin = phoneLogin;
        this.loginSettings = loginSettings;
        this.companies = companies;
        this.companyStore = companyStore;
    }

    @PostMapping(ApiPaths.AUTH_PHONE_CODE)
    public ApiResponse<Map<String, String>> sendCode(
            @RequestBody PhoneCodeRequest body, HttpServletRequest request) {
        String ip = clientIp(request);
        String msg = phoneLogin.sendCode(body == null ? null : body.phone(), ip);
        return new ApiResponse<>(ApiResponse.CODE_OK, msg, Map.of("message", msg));
    }

    @PostMapping(ApiPaths.AUTH_PHONE_LOGIN)
    public ApiResponse<Map<String, Object>> login(
            @RequestBody PhoneLoginRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        UserStore.PhoneAccount account = phoneLogin.verifyAndLogin(
                body == null ? null : body.phone(),
                body == null ? null : body.code());
        User u = account.user();
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList(
                AppUserDetailsService.authorities(u.roles()));
        TenantUser principal = new TenantUser(
                u.id(), account.companyId(), u.username(),
                u.passwordHash() == null ? "" : u.passwordHash(),
                u.enabled(), authorities);
        UsernamePasswordAuthenticationToken auth =
                UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        HttpSession session = request.getSession(true);
        session.setAttribute(AuthController.SESSION_LOGIN_METHOD, PhoneLoginService.METHOD_PHONE);
        securityContextRepository.saveContext(context, request, response);

        List<String> roles = principal.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
                .toList();
        return ApiResponse.ok(Map.of(
                "userId", u.id(),
                "username", u.username(),
                "roles", roles,
                "loginMethod", PhoneLoginService.METHOD_PHONE));
    }

    @GetMapping(ApiPaths.AUTH_LOGIN_OPTIONS)
    public ApiResponse<LoginOptionsDto> loginOptions(@RequestParam(value = "org", required = false) String org) {
        if (org != null && !org.isBlank()) {
            return companies.enabledCompany(org)
                    .map(c -> ApiResponse.ok(TenantContext.call(c, loginSettings::options)))
                    .orElseGet(() -> ApiResponse.ok(defaultOrCombinedOptions()));
        }
        return ApiResponse.ok(defaultOrCombinedOptions());
    }

    private LoginOptionsDto defaultOrCombinedOptions() {
        List<Company> list = companyStore.list().stream().filter(Company::enabled).toList();
        if (list.isEmpty()) {
            return TenantContext.call(Company.DEFAULT_ID, loginSettings::options);
        }
        boolean anyPw = false;
        boolean anyPh = false;
        for (Company c : list) {
            LoginOptionsDto o = TenantContext.call(c.id(), loginSettings::options);
            anyPw |= o.passwordEnabled();
            anyPh |= o.phoneEnabled();
        }
        return new LoginOptionsDto(anyPw, anyPh);
    }

    private static String clientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).strip();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
