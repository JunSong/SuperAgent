package com.superagent.web.integration;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.integration.IntegrationDto;
import com.superagent.api.integration.IntegrationTestResult;
import com.superagent.api.integration.SaveChannelModeRequest;
import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.platform.integration.ChannelModeService;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.integration.IntegrationTester;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** System Settings → integrations; under /api/v1/admin, so administrators only (security config). */
@RestController
public class IntegrationController {

    private final IntegrationService integrations;
    private final ChannelModeService modes;
    private final AppUrl appUrl;
    private final IntegrationTester tester;

    public IntegrationController(IntegrationService integrations, ChannelModeService modes, AppUrl appUrl,
                                 IntegrationTester tester) {
        this.integrations = integrations;
        this.modes = modes;
        this.appUrl = appUrl;
        this.tester = tester;
    }

    @GetMapping(ApiPaths.INTEGRATIONS)
    public ApiResponse<List<IntegrationDto>> list(HttpServletRequest request) {
        return ApiResponse.ok(integrations.list(appUrl.base(request)));
    }

    @PutMapping(ApiPaths.INTEGRATIONS + "/{key}")
    public ApiResponse<IntegrationDto> update(@PathVariable String key, @RequestBody SaveIntegrationRequest body,
                                              HttpServletRequest request) {
        return ApiResponse.ok(integrations.update(key, body, appUrl.base(request)));
    }

    /** Checks the credentials (the entered values, a blank secret standing for the stored one); nothing is saved. */
    @PostMapping(ApiPaths.INTEGRATIONS + "/{key}/test")
    public ApiResponse<IntegrationTestResult> test(@PathVariable String key,
                                                   @RequestBody(required = false) SaveIntegrationRequest body) {
        return ApiResponse.ok(tester.test(key, body == null ? null : body.values()));
    }

    /** The channel's inbound transport: long | webhook | auto. Connectors reconnect on the change. */
    @PutMapping(ApiPaths.INTEGRATIONS + "/{key}/mode")
    public ApiResponse<Void> setMode(@PathVariable String key, @RequestBody SaveChannelModeRequest body) {
        modes.setMode(key, body.mode());
        return ApiResponse.empty();
    }
}
