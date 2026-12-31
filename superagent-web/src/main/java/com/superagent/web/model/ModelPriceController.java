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
    /** Optional: the price readings the model page shows as recent changes. */
    private com.superagent.cost.ModelPriceWatch priceWatch;
    /** Optional: the company's capability profiles, which the router uses as hard constraints. */
    private com.superagent.cost.ModelCapabilities capabilities;
    /** Optional: proposals to change those profiles from what tasks actually showed. */
    private com.superagent.cost.ModelCapabilityProposals proposals;
    /** Optional: what the last 30 days of tasks showed per model and kind of work. */
    private com.superagent.observability.ObsInsightsService insights;
    /** Optional: the smoke-check prompts a model can be run against by hand; proposals do not wait for them. */
    private com.superagent.cost.ModelEvaluations evaluations;
    /** Optional: the router, for the company's ability-vs-price weighting. */
    private com.superagent.cost.routing.TaskModelRouter router;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRouter(com.superagent.cost.routing.TaskModelRouter router) {
        this.router = router;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvaluations(com.superagent.cost.ModelEvaluations evaluations) {
        this.evaluations = evaluations;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCapabilityProposals(com.superagent.cost.ModelCapabilityProposals proposals) {
        this.proposals = proposals;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setInsights(com.superagent.observability.ObsInsightsService insights) {
        this.insights = insights;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCapabilities(com.superagent.cost.ModelCapabilities capabilities) {
        this.capabilities = capabilities;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPriceWatch(com.superagent.cost.ModelPriceWatch priceWatch) {
        this.priceWatch = priceWatch;
    }

    public ModelPriceController(ModelPriceService prices) {
        this.prices = prices;
    }

    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES)
    public ApiResponse<ModelPricesDto> overview() {
        return ApiResponse.ok(prices.overview());
    }

    /** The capability profiles the company keeps; a model without one is unknown, not excluded. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capabilities")
    public ApiResponse<com.superagent.api.provider.ModelCapabilityDto.Tags> capabilityTags() {
        return ApiResponse.ok(new com.superagent.api.provider.ModelCapabilityDto.Tags(
                com.superagent.core.routing.ModelCapability.TAGS,
                com.superagent.core.routing.ModelCapability.MODALITIES));
    }

    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability")
    public ApiResponse<java.util.List<com.superagent.api.provider.ModelCapabilityDto>> capabilities() {
        if (capabilities == null) {
            return ApiResponse.ok(java.util.List.of());
        }
        return ApiResponse.ok(capabilities.all().values().stream().map(ModelPriceController::capabilityDto).toList());
    }

    /** Last 30 days of task outcomes per model and kind of work, shown beside the capability profiles. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/results")
    public ApiResponse<java.util.List<com.superagent.api.observability.ObsModelResultDto>> capabilityResults() {
        if (insights == null) {
            return ApiResponse.ok(java.util.List.of());
        }
        java.time.Instant now = java.time.Instant.now();
        return ApiResponse.ok(insights.modelResults(now.minus(java.time.Duration.ofDays(30)), now));
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability")
    public ApiResponse<com.superagent.api.provider.ModelCapabilityDto> saveCapability(
            @RequestParam String model, @RequestBody(required = false) com.superagent.api.provider.ModelCapabilityDto.Update req) {
        var saved = capabilities.update(model, req == null ? null : req.scores(),
                req == null ? null : req.modalities(), req == null ? null : req.maxContextTokens(),
                req == null ? null : req.note());
        return ApiResponse.ok(capabilityDto(saved));
    }

    @DeleteMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability")
    public ApiResponse<java.util.List<com.superagent.api.provider.ModelCapabilityDto>> removeCapability(
            @RequestParam String model) {
        capabilities.remove(model);
        return capabilities();
    }

    /** How ability counts against price when scoring models for a task; 0.6 unless the company changed it. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/weights")
    public ApiResponse<com.superagent.api.provider.ModelRoutingWeightsDto> weights() {
        return ApiResponse.ok(new com.superagent.api.provider.ModelRoutingWeightsDto(
                router == null ? com.superagent.cost.routing.TaskModelRouter.DEFAULT_ABILITY_WEIGHT
                        : router.abilityWeight()));
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/weights")
    public ApiResponse<com.superagent.api.provider.ModelRoutingWeightsDto> saveWeights(
            @RequestBody com.superagent.api.provider.ModelRoutingWeightsDto req) {
        return ApiResponse.ok(new com.superagent.api.provider.ModelRoutingWeightsDto(
                router.saveAbilityWeight(req.abilityWeight())));
    }

    /** The company's optional smoke-check prompts per kind of work; approving a proposal does not wait for them. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/eval-set")
    public ApiResponse<java.util.Map<String, java.util.List<com.superagent.cost.ModelEvaluations.Prompt>>> evalSet() {
        return ApiResponse.ok(evaluations == null ? java.util.Map.of() : evaluations.set());
    }

    @PutMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/eval-set")
    public ApiResponse<java.util.Map<String, java.util.List<com.superagent.cost.ModelEvaluations.Prompt>>> saveEvalSet(
            @RequestBody java.util.Map<String, java.util.List<com.superagent.cost.ModelEvaluations.Prompt>> req) {
        return ApiResponse.ok(evaluations.saveSet(req == null ? java.util.Map.of() : req));
    }

    /** Runs a model against its tag's prompts now for a quick check; approving a proposal does not wait for it. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/evaluate")
    public ApiResponse<com.superagent.cost.ModelEvaluations.Result> evaluate(
            @RequestParam String model, @RequestParam String tag) {
        return ApiResponse.ok(evaluations.evaluate(model, tag).orElseThrow(
                () -> new com.superagent.core.error.NotFoundException("这个标签还没有评测题")));
    }

    /** Re-checks model releases now and proposes a review where a profile's model moved to a new version. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/proposals/releases")
    public ApiResponse<java.util.List<com.superagent.cost.ModelCapabilityProposals.Proposal>> checkReleases() {
        return ApiResponse.ok(proposals == null || prices == null ? java.util.List.of()
                : proposals.checkReleases(prices));
    }

    /** Pending proposals from the last 30 days of task outcomes; nothing is applied until approved. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/proposals")
    public ApiResponse<java.util.List<com.superagent.cost.ModelCapabilityProposals.Proposal>> proposals() {
        return ApiResponse.ok(proposals == null ? java.util.List.of() : proposals.list());
    }

    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/proposals/generate")
    public ApiResponse<java.util.List<com.superagent.cost.ModelCapabilityProposals.Proposal>> generateProposals() {
        return ApiResponse.ok(proposals == null ? java.util.List.of() : proposals.generate());
    }

    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/proposals/{id}/approve")
    public ApiResponse<com.superagent.cost.ModelCapabilityProposals.Proposal> approveProposal(
            @org.springframework.web.bind.annotation.PathVariable String id) {
        return ApiResponse.ok(proposals.approve(id).orElseThrow(
                () -> new com.superagent.core.error.NotFoundException("没有这条待确认的提案")));
    }

    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/proposals/{id}/reject")
    public ApiResponse<com.superagent.cost.ModelCapabilityProposals.Proposal> rejectProposal(
            @org.springframework.web.bind.annotation.PathVariable String id) {
        return ApiResponse.ok(proposals.reject(id).orElseThrow(
                () -> new com.superagent.core.error.NotFoundException("没有这条待确认的提案")));
    }

    /** Undoes the last save of a profile (as a new version), for a change approved by mistake. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/capability/rollback")
    public ApiResponse<com.superagent.api.provider.ModelCapabilityDto> rollbackCapability(@RequestParam String model) {
        return ApiResponse.ok(capabilityDto(capabilities.rollback(model).orElseThrow(
                () -> new com.superagent.core.error.NotFoundException("这个模型没有可回滚的上一版"))));
    }

    private static com.superagent.api.provider.ModelCapabilityDto capabilityDto(
            com.superagent.core.routing.ModelCapability c) {
        return new com.superagent.api.provider.ModelCapabilityDto(c.model(), c.scores(),
                java.util.List.copyOf(c.modalities()), c.maxContextTokens(), c.note(), c.version(), c.updatedAt(),
                c.source(), c.confidence(), c.reviewedBy(), c.reviewDue(), c.overdue());
    }

    /** What the vendors last changed, newest first: a rise of 10% or more was announced as an alert. */
    @GetMapping(ApiPaths.ADMIN_MODEL_PRICES + "/changes")
    public ApiResponse<java.util.List<com.superagent.api.provider.ModelPriceChangeDto>> priceChanges() {
        if (priceWatch == null) {
            return ApiResponse.ok(java.util.List.of());
        }
        return ApiResponse.ok(priceWatch.recent().stream()
                .map(c -> new com.superagent.api.provider.ModelPriceChangeDto(c.model(), c.beforeInput(),
                        c.beforeOutput(), c.afterInput(), c.afterOutput(), c.change()))
                .toList());
    }

    /** Reads the price directory now instead of waiting for the next check. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/refresh")
    public ApiResponse<ModelPricesDto> refresh() {
        prices.refresh();
        return ApiResponse.ok(prices.overview());
    }

    /** Opens the Models page's catalogue: the available models are already recorded from the API keys. */
    @PostMapping(ApiPaths.ADMIN_MODEL_PRICES + "/discover")
    public ApiResponse<ModelPricesDto> discoverModels() {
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
