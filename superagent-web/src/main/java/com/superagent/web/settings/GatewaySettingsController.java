package com.superagent.web.settings;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.gateway.GatewaySettingsDtos;
import com.superagent.gateway.GatewayPolicyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Company model-gateway policy on the existing settings surface.
 * {@code GET/PUT /api/v1/settings/gateway} — write is admin-only via {@code SecurityConfig}
 * ({@code /api/v1/settings/**}). Tenant comes from the authenticated {@code TenantContext}.
 */
@RestController
public class GatewaySettingsController {

    private final GatewayPolicyService policy;

    public GatewaySettingsController(GatewayPolicyService policy) {
        this.policy = policy;
    }

    @GetMapping(ApiPaths.SETTINGS_GATEWAY)
    public ApiResponse<GatewaySettingsDtos.View> get() {
        return ApiResponse.ok(new GatewaySettingsDtos.View(
                policy.get().managedClis(),
                policy.managedClisInherited(),
                policy.eligibleClis()));
    }

    /**
     * Partial update. Omitted / null {@code managedClis} leaves inheritance and the company value alone;
     * {@code []} saves an explicit empty list (gateway off). Writes are ADMIN-only ({@code /api/v1/settings/**}).
     */
    @PutMapping(ApiPaths.SETTINGS_GATEWAY)
    public ApiResponse<GatewaySettingsDtos.View> update(@RequestBody(required = false) GatewaySettingsDtos.Update request) {
        policy.update(null, request == null ? null : request.managedClis());
        return get();
    }
}
