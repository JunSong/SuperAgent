package com.superagent.web.apikey;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.platform.apikey.ApiKeyService;
import com.superagent.platform.provider.ProviderService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The company's shared API key pool (admin-only: under /admin, see SecurityConfig). */
@RestController
public class ApiKeyController {

    private final ApiKeyService keys;
    private final ProviderService providers;

    public ApiKeyController(ApiKeyService keys, ProviderService providers) {
        this.keys = keys;
        this.providers = providers;
    }

    @GetMapping(ApiPaths.ADMIN_API_KEYS)
    public ApiResponse<List<ApiKeyDto>> list() {
        return ApiResponse.ok(keys.list());
    }

    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/model-counts")
    public ApiResponse<java.util.Map<String, Long>> modelCounts() {
        return ApiResponse.ok(keys.modelCounts());
    }

    /** Read-only server-local CLI logins, which can be used only when explicitly enabled. */
    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/local-logins")
    public ApiResponse<List<ApiKeyDto.LocalLogin>> localLogins() {
        return ApiResponse.ok(providers.localLogins().stream().map(l -> new ApiKeyDto.LocalLogin(l.cli(), l.loggedIn())).toList());
    }

    /** Models last found with the server's read-only Codex subscription login. */
    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/local-logins/codex/models")
    public ApiResponse<List<ApiKeyDto.Discovered>> localCodexModels() {
        return ApiResponse.ok(localCodexModelsDto());
    }

    /** Re-list and re-check models using the server's local Codex subscription login. */
    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/local-logins/codex/models/refresh")
    public ApiResponse<List<ApiKeyDto.Discovered>> refreshLocalCodexModels() {
        providers.refreshLocalLoginModelsNow();
        return ApiResponse.ok(localCodexModelsDto());
    }

    private List<ApiKeyDto.Discovered> localCodexModelsDto() {
        return providers.localLoginModels().stream()
                .map(m -> new ApiKeyDto.Discovered(m.id(), "codex", "local Codex login",
                        "ok".equals(m.status()) ? "ok" : "error", null,
                        "ok".equals(m.status()) ? m.error()
                                : (m.error() == null || m.error().isBlank() ? "尚未完成可用性检查" : m.error())))
                .toList();
    }

    /** The models the pool's keys can reach, each with the CLI that should run it. */
    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/models")
    public ApiResponse<List<ApiKeyDto.Discovered>> discover() {
        return ApiResponse.ok(keys.discover());
    }

    /** Adds the keys already configured in this server's CLI configs to the shared pool. */
    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/import")
    public ApiResponse<ApiKeyDto.ImportResult> importMachine() {
        return ApiResponse.ok(keys.importMachine());
    }

    /** Tries a key before it is saved: the add dialog's Test button. Nothing is stored. */
    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/test")
    public ApiResponse<ApiKeyDto.TestResult> test(@RequestBody ApiKeyDto.Save body) {
        return ApiResponse.ok(keys.test(body));
    }

    /** The edit dialog's Test: an empty key means the saved one, tried against the endpoints in the form. */
    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/test")
    public ApiResponse<ApiKeyDto.TestResult> testSaved(@PathVariable String id, @RequestBody ApiKeyDto.Save body) {
        return ApiResponse.ok(keys.testSaved(id, body));
    }

    @PostMapping(ApiPaths.ADMIN_API_KEYS)
    public ApiResponse<ApiKeyDto> create(@RequestBody ApiKeyDto.Save body) {
        return ApiResponse.ok(keys.create(body));
    }

    @PutMapping(ApiPaths.ADMIN_API_KEYS + "/{id}")
    public ApiResponse<ApiKeyDto> update(@PathVariable String id, @RequestBody ApiKeyDto.Save body) {
        return ApiResponse.ok(keys.update(id, body));
    }

    @DeleteMapping(ApiPaths.ADMIN_API_KEYS + "/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        keys.delete(id);
        return ApiResponse.ok(null);
    }

    /** The models this key can reach, for its detail page (and its Refresh). */
    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/models")
    public ApiResponse<List<ApiKeyDto.Discovered>> models(@PathVariable String id) {
        return ApiResponse.ok(keys.models(id));
    }

    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/models/refresh")
    public ApiResponse<List<ApiKeyDto.Discovered>> refreshModels(@PathVariable String id) {
        return ApiResponse.ok(keys.refreshModelsNow(id));
    }

    @GetMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/models/checking")
    public ApiResponse<Boolean> modelsChecking(@PathVariable String id) {
        return ApiResponse.ok(keys.modelsChecking(id));
    }

    /** One real call through the key's endpoint now; the result also updates its status. */
    @PostMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/check")
    public ApiResponse<ApiKeyDto> check(@PathVariable String id) {
        return ApiResponse.ok(keys.checkNow(id));
    }

    @PutMapping(ApiPaths.ADMIN_API_KEYS + "/{id}/enabled")
    public ApiResponse<ApiKeyDto> setEnabled(@PathVariable String id, @RequestBody ApiKeyDto.SetEnabled body) {
        return ApiResponse.ok(keys.setEnabled(id, body.enabled()));
    }

    @PutMapping(ApiPaths.ADMIN_API_KEYS + "/order")
    public ApiResponse<List<ApiKeyDto>> order(@RequestBody ApiKeyDto.Order body) {
        return ApiResponse.ok(keys.order(body.ids()));
    }
}
