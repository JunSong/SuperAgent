package com.superagent.platform.sso;

import com.superagent.api.integration.IntegrationDto;
import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.api.sso.SsoSettingsDto;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.settings.LoginSettingsService;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * SSO on the login configuration page: the OIDC provider's settings (kept out of the Integrations page) and which
 * SSO methods are ready. OIDC can only be switched on when its required fields are filled, and while SSO is the only
 * way in the last ready method can't be switched off.
 */
@Service
public class SsoSettingsService {

    private static final String PROVIDER = "oidc";

    private final IntegrationService integrations;
    private final SsoService sso;
    private final LoginSettingsService loginSettings;

    public SsoSettingsService(IntegrationService integrations, SsoService sso, LoginSettingsService loginSettings) {
        this.integrations = integrations;
        this.sso = sso;
        this.loginSettings = loginSettings;
    }

    public SsoSettingsDto get(String baseUrl) {
        return new SsoSettingsDto(oidc(baseUrl), sso.methods(TenantContext.require()));
    }

    /** Saves the OIDC provider's settings; refused when it would be switched on incomplete or switched off as the last one. */
    public SsoSettingsDto saveOidc(SaveIntegrationRequest request, String baseUrl) {
        String company = TenantContext.require();
        IntegrationDto current = oidc(baseUrl);
        Map<String, String> values = request == null || request.values() == null ? Map.of() : request.values();
        boolean was = current.enabled();
        boolean next = request == null || request.enabled() == null ? was : request.enabled();
        if (next) {
            for (IntegrationDto.Field f : current.fields()) {
                if (!f.required()) {
                    continue;
                }
                String given = values.get(f.key());
                boolean filled = given != null && !given.isBlank();
                // A stored secret counts: the browser never gets it to send back.
                if (!filled && !(f.secret() && f.set())) {
                    throw new IllegalArgumentException("开启 SSO 前请先填写：" + f.label());
                }
            }
        }
        if (was && !next && loginSettings.ssoForced()
                && sso.methods(company).stream().noneMatch(m -> !PROVIDER.equals(m.provider()) && m.ready())) {
            throw new IllegalArgumentException("当前只允许 SSO 登录：这是唯一的 SSO 方式，请先关闭「只允许 SSO 登录」");
        }
        integrations.update(IntegrationService.OIDC,
                request == null ? new SaveIntegrationRequest(null, Map.of()) : request, baseUrl);
        return get(baseUrl);
    }

    private IntegrationDto oidc(String baseUrl) {
        return integrations.list(baseUrl).stream().filter(i -> IntegrationService.OIDC.equals(i.key()))
                .findFirst().orElseThrow(() -> new IllegalStateException("OIDC integration is not defined"));
    }
}
