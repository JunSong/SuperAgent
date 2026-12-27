package com.superagent.web.settings;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.api.sso.SsoSettingsDto;
import com.superagent.platform.sso.SsoSettingsService;
import com.superagent.web.integration.AppUrl;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** SSO on the login configuration page (admins only): the OIDC provider's settings and which methods are ready. */
@RestController
public class SsoSettingsController {

    private final SsoSettingsService settings;
    private final AppUrl appUrl;

    public SsoSettingsController(SsoSettingsService settings, AppUrl appUrl) {
        this.settings = settings;
        this.appUrl = appUrl;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.LOGIN_SSO)
    public ApiResponse<SsoSettingsDto> get(HttpServletRequest request) {
        return ApiResponse.ok(settings.get(appUrl.base(request)));
    }

    /** Saves the OIDC provider's settings; it can only be switched on when the required fields are filled. */
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.LOGIN_SSO + "/oidc")
    public ApiResponse<SsoSettingsDto> saveOidc(@RequestBody SaveIntegrationRequest body, HttpServletRequest request) {
        return ApiResponse.ok(settings.saveOidc(body, appUrl.base(request)));
    }
}
