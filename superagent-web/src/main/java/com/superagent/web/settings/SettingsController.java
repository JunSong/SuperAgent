package com.superagent.web.settings;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.settings.LoginSettingsDto;
import com.superagent.api.settings.RequirementSettingsDto;
import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.platform.settings.BrandingService;
import com.superagent.platform.settings.LoginSettingsService;
import com.superagent.platform.settings.RequirementSettingsService;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.tenant.CompanyStatusService;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.Map;

/** System settings: any signed-in user may read them, only admins may change them (see SecurityConfig). */
@RestController
public class SettingsController {

    private final SettingsService settingsService;
    private final RequirementSettingsService requirementSettings;
    private final BrandingService branding;
    private final LoginSettingsService loginSettings;
    private final CompanyStatusService companyStatus;
    public SettingsController(SettingsService settingsService, RequirementSettingsService requirementSettings,
                              BrandingService branding, LoginSettingsService loginSettings,
                              CompanyStatusService companyStatus) {
        this.settingsService = settingsService;
        this.requirementSettings = requirementSettings;
        this.branding = branding;
        this.loginSettings = loginSettings;
        this.companyStatus = companyStatus;
    }

    /** The company's state, quotas and current usage. */
    @GetMapping(ApiPaths.SETTINGS + "/company-status")
    public ApiResponse<com.superagent.api.settings.CompanyStatusDto> companyStatus() {
        return ApiResponse.ok(companyStatus.status());
    }

    /** The company's own quota limits, set by its administrators: 0 means unlimited. */
    @PutMapping(ApiPaths.SETTINGS + "/company-quota")
    public ApiResponse<com.superagent.api.settings.CompanyStatusDto> updateCompanyQuota(
            @RequestBody com.superagent.api.settings.CompanyQuotaRequest request, Authentication authentication) {
        return ApiResponse.ok(companyStatus.update(request, actor(authentication)));
    }

    @GetMapping(ApiPaths.SETTINGS)
    public ApiResponse<SystemSettingsDto> get() {
        return ApiResponse.ok(settingsService.get());
    }

    @PutMapping(ApiPaths.SETTINGS)
    public ApiResponse<SystemSettingsDto> update(@RequestBody SystemSettingsDto request, Authentication authentication) {
        return ApiResponse.ok(settingsService.update(actor(authentication), request));
    }

    /** The inbox's rules: how long a conversation stays quiet before it is handled, and when the digest goes out. */
    @GetMapping(ApiPaths.SETTINGS + "/inbox")
    public ApiResponse<com.superagent.api.settings.InboxSettingsDto> inbox() {
        return ApiResponse.ok(settingsService.inboxSettings());
    }

    @PutMapping(ApiPaths.SETTINGS + "/inbox")
    public ApiResponse<com.superagent.api.settings.InboxSettingsDto> updateInbox(
            @RequestBody com.superagent.api.settings.InboxSettingsDto request, Authentication authentication) {
        return ApiResponse.ok(settingsService.updateInbox(actor(authentication), request));
    }

    /** Where the company manages its requirements: built in, or an external platform (Jira / Confluence). */
    @GetMapping(ApiPaths.SETTINGS + "/requirement")
    public ApiResponse<RequirementSettingsDto> requirement() {
        return ApiResponse.ok(requirementSettings.get());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.SETTINGS + "/requirement")
    public ApiResponse<RequirementSettingsDto> updateRequirement(@RequestBody RequirementSettingsDto request,
                                                                 Authentication authentication) {
        return ApiResponse.ok(requirementSettings.update(actor(authentication), request));
    }

    private static String actor(Authentication authentication) {
        return authentication == null ? "admin" : authentication.getName();
    }

    /** Sign-in methods, SMS parameters and verification rules (admin only). */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.LOGIN_SETTINGS)
    public ApiResponse<LoginSettingsDto> loginSettings() {
        return ApiResponse.ok(loginSettings.get());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.LOGIN_SETTINGS)
    public ApiResponse<LoginSettingsDto> updateLoginSettings(
            @RequestBody LoginSettingsDto request, Authentication authentication) {
        String actor = authentication == null ? "admin" : authentication.getName();
        return ApiResponse.ok(loginSettings.update(request, actor));
    }

    /** Sends one test SMS through the saved SMS provider: phone sign-in can only be turned on once this succeeds. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(ApiPaths.LOGIN_SMS_VERIFY)
    public ApiResponse<LoginSettingsDto> verifySms(@RequestBody java.util.Map<String, String> body,
                                                   Authentication authentication) {
        String actor = authentication == null ? "admin" : authentication.getName();
        return ApiResponse.ok(loginSettings.verifySms(body == null ? null : body.get("phone"), actor));
    }

    /** Whether a company logo replaces SuperAgent's. */
    @GetMapping(ApiPaths.SETTINGS + "/logo")
    public ApiResponse<Boolean> hasLogo() {
        return ApiResponse.ok(branding.custom());
    }

    /** The same answer for the sign-in page, which has no one signed in yet: the bundled mark shows unless this is true. */
    @GetMapping(ApiPaths.BRANDING_CUSTOM)
    public ApiResponse<Boolean> customOnLogin() {
        return ApiResponse.ok(branding.custom());
    }

    @PutMapping(ApiPaths.SETTINGS + "/logo")
    public ApiResponse<Void> setLogo(@RequestBody Map<String, String> body) {
        branding.setLogo(body.get("data"));
        return ApiResponse.empty();
    }

    @DeleteMapping(ApiPaths.SETTINGS + "/logo")
    public ApiResponse<Void> resetLogo() {
        branding.resetLogo();
        return ApiResponse.empty();
    }

    /** The logo itself, for everyone (the sign-in page too). Revalidated on every load, so a change shows at once. */
    @GetMapping(ApiPaths.BRANDING_LOGO)
    public ResponseEntity<byte[]> logo() {
        ImageAttachmentStore.StoredImage logo = branding.logo();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(logo.mediaType()))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noCache())
                .eTag(Integer.toHexString(Arrays.hashCode(logo.bytes())))
                .body(logo.bytes());
    }
}
