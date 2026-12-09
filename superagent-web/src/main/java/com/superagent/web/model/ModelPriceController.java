package com.superagent.web.model;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.provider.ModelPricesDto;
import com.superagent.cost.ModelPriceService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The company's model list: which models people may use, what each costs, its tier and whether tasks may use it
 * (admin-only: under /admin, see SecurityConfig).
 */
@RestController
public class ModelPriceController {

    private final ModelPriceService prices;
    /** Optional: the shared key pool, used to discover the models the company's keys can reach. */
    private com.superagent.platform.apikey.ApiKeyService apiKeys;
    /** Optional: exposes the last manually refreshed local Codex catalogue alongside the API-key catalogue. */
    private com.superagent.platform.provider.ProviderService providers;

    public ModelPriceController(ModelPriceService prices) {
        this.prices = prices;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setApiKeys(com.superagent.platform.apikey.ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviders(com.superagent.platform.provider.ProviderService providers) {
        this.providers = providers;
    }

    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES)
    public ApiResponse<ModelPricesDto> overview() {
        return ApiResponse.ok(prices.overview());
    }

    /** Reads the price directory now instead of waiting for the next check. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/refresh")
    public ApiResponse<ModelPricesDto> refresh() {
        prices.refresh();
        return ApiResponse.ok(prices.overview());
    }

    /** Reads current API-key model lists into the add-model cache; it does not run or probe any CLI. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/discover")
    public ApiResponse<ModelPricesDto> discoverModels() {
        if (apiKeys != null) {
            try {
                java.util.Map<String, String> cliById = new java.util.HashMap<>();
                java.util.Map<String, java.util.List<String>> keysById = new java.util.HashMap<>();
                apiKeys.discover().forEach(d -> {
                    cliById.putIfAbsent(d.id(), d.cli());
                    if (d.keyName() != null && !d.keyName().isBlank()) {
                        keysById.computeIfAbsent(d.id(), k -> new java.util.ArrayList<>());
                        if (!keysById.get(d.id()).contains(d.keyName())) {
                            keysById.get(d.id()).add(d.keyName());
                        }
                    }
                });
                if (providers != null && providers.localLogins().stream().anyMatch(l -> "codex".equals(l.cli()) && l.loggedIn())) {
                    providers.localLoginModels().stream().filter(m -> "ok".equals(m.status())).forEach(m ->
                            cliById.putIfAbsent(m.id(), "codex"));
                }
                prices.setDiscovered(cliById, keysById);
            } catch (RuntimeException e) {
                // A failed endpoint is simply absent from this new discovery; do not retain its old models.
                prices.setDiscovered(java.util.Map.of(), java.util.Map.of());
            }
        }
        return ApiResponse.ok(prices.overview());
    }

    /** Points a model at another installed, protocol-compatible CLI; null goes back to the vendor's own. */
    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/cli")
    public ApiResponse<ModelPricesDto> setCli(@RequestParam String model, @RequestBody ModelPricesDto.SetCli body) {
        return ApiResponse.ok(prices.setCli(model, body.cli()));
    }

    /** Pins a model as its tier's recommendation, or puts that tier back to the cheapest usable model. */
    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/recommended")
    public ApiResponse<ModelPricesDto> setRecommended(@RequestParam String model,
                                                      @RequestBody ModelPricesDto.SetRecommended body) {
        return ApiResponse.ok(prices.setRecommended(model, body.recommended()));
    }

    /** Model ids may contain slashes, so the model goes in the query. */
    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/price")
    public ApiResponse<ModelPricesDto> setPrice(@RequestParam String model, @RequestBody ModelPricesDto.SetPrice body) {
        return ApiResponse.ok(prices.setPrice(model, body.input(), body.output(), body.cacheRead(), body.cacheWrite()));
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/tasks")
    public ApiResponse<ModelPricesDto> setForTasks(@RequestParam String model, @RequestBody ModelPricesDto.SetForTasks body) {
        return ApiResponse.ok(prices.setForTasks(model, body.forTasks()));
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/tier")
    public ApiResponse<ModelPricesDto> setTier(@RequestParam String model, @RequestBody ModelPricesDto.SetTier body) {
        return ApiResponse.ok(prices.setTier(model, body.tier()));
    }

    /** Adds a model that can run to the company's list (switched on). */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/models")
    public ApiResponse<ModelPricesDto> add(@RequestParam String model, @RequestBody(required = false) ModelPricesDto.Add body) {
        return ApiResponse.ok(prices.addModel(model, body == null ? null : body.tier()));
    }

    /** Adds every model that the current keys or local subscription login can run, each in the tier its price gives it. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/models/all")
    public ApiResponse<ModelPricesDto> addAllRunnable() {
        return ApiResponse.ok(prices.addAllRunnable());
    }

    /** Bulk enable / disable / tasks-on / tasks-off / remove from the list's checkboxes. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/bulk")
    public ApiResponse<ModelPricesDto> bulk(@RequestBody(required = false) ModelPricesDto.Bulk body) {
        return ApiResponse.ok(prices.bulk(body == null ? null : body.action(),
                body == null || body.models() == null ? java.util.List.of() : body.models()));
    }

    @DeleteMapping(ApiPaths.ADMIN_MODEL_PRICES + "/models")
    public ApiResponse<ModelPricesDto> remove(@RequestParam String model) {
        return ApiResponse.ok(prices.removeModel(model));
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/enabled")
    public ApiResponse<ModelPricesDto> setEnabled(@RequestParam String model, @RequestBody ModelPricesDto.SetEnabled body) {
        return ApiResponse.ok(prices.setEnabled(model, body.enabled()));
    }
}
