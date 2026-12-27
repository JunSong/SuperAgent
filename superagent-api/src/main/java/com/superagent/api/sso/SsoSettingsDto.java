package com.superagent.api.sso;

import com.superagent.api.integration.IntegrationDto;

import java.util.List;

/**
 * The company's SSO settings for the login configuration page: {@code oidc} is the OpenID Connect provider configured
 * there, and {@code methods} every SSO method with whether it can sign people in now.
 */
public record SsoSettingsDto(IntegrationDto oidc, List<Method> methods) {

    /**
     * One SSO method: {@code provider} is wecom / feishu / dingtalk / oidc; {@code ready} means it is configured,
     * switched on and usable now; {@code inOfficeSuite} means it is configured under Office suites, not on the SSO
     * tab (all but OIDC).
     */
    public record Method(String provider, String label, boolean ready, boolean inOfficeSuite) {
    }
}
