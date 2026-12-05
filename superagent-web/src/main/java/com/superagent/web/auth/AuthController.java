package com.superagent.web.auth;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.auth.MeDto;
import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.org.OrgStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.user.AccountService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Identity endpoint. Login and logout are handled by Spring Security filters at
 * {@code /api/v1/auth/login} and {@code /api/v1/auth/logout}; this exposes the
 * current user for the SPA.
 */
@RestController
public class AuthController {

    public static final String SESSION_LOGIN_METHOD = "sa.loginMethod";

    private final UserStore users;
    private final OrgStore org;
    private final SettingsService settings;
    private final AccountService account;

    public AuthController(UserStore users, OrgStore org, SettingsService settings, AccountService account) {
        this.users = users;
        this.org = org;
        this.settings = settings;
        this.account = account;
    }

    @GetMapping(ApiPaths.AUTH + "/me")
    public ApiResponse<MeDto> me(Authentication authentication, HttpServletRequest request) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
                .toList();
        String id = authentication.getName();
        User me = users.findById(id).orElse(null);
        String username = me == null ? id : me.username();
        String displayName = me == null || me.displayName() == null || me.displayName().isBlank() ? username : me.displayName();
        boolean admin = roles.contains("ADMIN");
        SystemSettingsDto company = settings.get();
        HttpSession session = request == null ? null : request.getSession(false);
        Object inSession = session == null ? null : session.getAttribute(SESSION_LOGIN_METHOD);
        String lastLoginMethod = inSession instanceof String s && !s.isBlank()
                ? s : users.lastLoginMethod(id).orElse(null);
        return ApiResponse.ok(new MeDto(id, username, displayName, roles, admin, org.teams(id), company.companyName(),
                company.companyShortName(), account.avatarVersion(id), account.canChangePassword(id),
                TenantContext.require(), me != null && me.mustChangePassword(), lastLoginMethod));
    }
}
