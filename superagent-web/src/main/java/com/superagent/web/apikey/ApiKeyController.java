package com.superagent.web.apikey;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.apikey.ApiKeyDto;
import com.superagent.platform.apikey.ApiKeyService;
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

    public ApiKeyController(ApiKeyService keys) {
        this.keys = keys;
    }

    @GetMapping(ApiPaths.ADMIN_API_KEYS)
    public ApiResponse<List<ApiKeyDto>> list() {
        return ApiResponse.ok(keys.list());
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
