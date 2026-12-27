package com.superagent.web.knowledge;

import com.superagent.agent.AgentService;
import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.knowledge.AuthorizeKnowledgeBaseRequest;
import com.superagent.api.knowledge.KnowledgeAdapterDto;
import com.superagent.api.knowledge.CreateKnowledgeBaseRequest;
import com.superagent.api.knowledge.KnowledgeAuthDto;
import com.superagent.api.knowledge.KnowledgeBaseDto;
import com.superagent.api.knowledge.KnowledgeBaseSummaryDto;
import com.superagent.api.knowledge.KnowledgeEmbeddingDto;
import com.superagent.api.knowledge.KnowledgeRetrievalRowDto;
import com.superagent.api.knowledge.KnowledgeSearchResultDto;
import com.superagent.api.knowledge.KnowledgeSearchSettingsDto;
import com.superagent.api.knowledge.KnowledgeSelectionDto;
import com.superagent.api.knowledge.UpdateKnowledgeBaseRequest;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.knowledge.KnowledgeSearch;
import com.superagent.core.knowledge.KnowledgeSearchQuery;
import com.superagent.core.knowledge.KnowledgeSearchResult;
import com.superagent.core.knowledge.KnowledgeSelection;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.files.FileKnowledgeIndex;
import com.superagent.knowledge.KnowledgeBaseService;
import com.superagent.knowledge.KnowledgeEmbeddingEndpoint;
import com.superagent.knowledge.KnowledgeEmbeddingService;
import com.superagent.knowledge.KnowledgeOAuthException;
import com.superagent.knowledge.KnowledgeOAuthService;
import com.superagent.knowledge.KnowledgeRetrievalStats;
import com.superagent.knowledge.KnowledgeSearchSettings;
import com.superagent.project.ProjectService;
import com.superagent.web.integration.AppUrl;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Knowledge bases: configuration, per-person authorisation, and the one search behind the search page. */
@RestController
public class KnowledgeController {

    private final KnowledgeBaseService bases;
    private final KnowledgeEmbeddingService embeddings;
    private final KnowledgeSearch search;
    private final AgentService agents;
    private final ProjectService projects;
    private final KnowledgeOAuthService oauth;
    private final AppUrl appUrl;
    /** Optional: how many searches found anything, and what their embeddings cost — read together. */
    private KnowledgeRetrievalStats retrieval;
    private UsageStore usage;
    private KnowledgeSearchSettings searchSettings;
    private FileKnowledgeIndex fileIndex;

    @Autowired(required = false)
    void setRetrievalStats(KnowledgeRetrievalStats retrieval) {
        this.retrieval = retrieval;
    }

    @Autowired(required = false)
    void setUsage(UsageStore usage) {
        this.usage = usage;
    }

    @Autowired(required = false)
    void setSearchSettings(KnowledgeSearchSettings searchSettings) {
        this.searchSettings = searchSettings;
    }

    private KnowledgeEmbeddingEndpoint embeddingEndpoint; // optional: null in tests

    @Autowired(required = false)
    void setEmbeddingEndpoint(KnowledgeEmbeddingEndpoint embeddingEndpoint) {
        this.embeddingEndpoint = embeddingEndpoint;
    }

    @Autowired(required = false)
    void setFileIndex(FileKnowledgeIndex fileIndex) {
        this.fileIndex = fileIndex;
    }

    public KnowledgeController(KnowledgeBaseService bases, KnowledgeEmbeddingService embeddings,
                               KnowledgeSearch search, AgentService agents,
                               ProjectService projects, KnowledgeOAuthService oauth, AppUrl appUrl) {
        this.bases = bases;
        this.embeddings = embeddings;
        this.search = search;
        this.agents = agents;
        this.projects = projects;
        this.oauth = oauth;
        this.appUrl = appUrl;
    }

    /** Searches and how many found anything, beside what the query embeddings cost that day. */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.KNOWLEDGE + "/retrieval")
    public ApiResponse<List<KnowledgeRetrievalRowDto>> retrieval(@RequestParam(defaultValue = "30") int days) {
        if (retrieval == null) {
            return ApiResponse.ok(List.of());
        }
        int window = Math.max(1, Math.min(days, 90));
        Map<LocalDate, Double> costs = new HashMap<>();
        if (usage != null) {
            Instant to = Instant.now();
            Instant from = to.minus(Duration.ofDays(window));
            for (UsageRecord r : usage.between(null, from, to)) {
                if (!UsageContext.SOURCE_KNOWLEDGE_QUERY.equals(r.source())) {
                    continue;
                }
                costs.merge(LocalDate.ofInstant(r.at(), ZoneOffset.UTC),
                        r.costUsd() == null ? 0 : r.costUsd(), Double::sum);
            }
        }
        return ApiResponse.ok(retrieval.days(window).stream()
                .map(d -> new KnowledgeRetrievalRowDto(d.day().toString(), d.searches(), d.found(), d.hits(),
                        d.hitRate(), costs.getOrDefault(d.day(), 0.0)))
                .toList());
    }

    /** Vector usage and the caps on hits, snippet length and searches per round. */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.KNOWLEDGE + "/search-settings")
    public ApiResponse<KnowledgeSearchSettingsDto> searchSettings() {
        return ApiResponse.ok(dto(currentSettings()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.KNOWLEDGE + "/search-settings")
    public ApiResponse<KnowledgeSearchSettingsDto> saveSearchSettings(@RequestBody KnowledgeSearchSettingsDto request) {
        if (searchSettings == null) {
            return ApiResponse.ok(dto(KnowledgeSearchSettings.DEFAULTS));
        }
        return ApiResponse.ok(dto(searchSettings.save(new KnowledgeSearchSettings.Settings(request.vectorMode(),
                request.maxHits(), request.snippetChars(), request.maxPerRound(), request.rerank()))));
    }

    private KnowledgeSearchSettings.Settings currentSettings() {
        return searchSettings == null ? KnowledgeSearchSettings.DEFAULTS : searchSettings.current();
    }

    private static KnowledgeSearchSettingsDto dto(KnowledgeSearchSettings.Settings s) {
        return new KnowledgeSearchSettingsDto(s.vectorMode(), s.maxHits(), s.snippetChars(), s.maxPerRound(),
                s.rerank());
    }

    public ApiResponse<KnowledgeSelectionDto> selection(@RequestParam String scopeType, @RequestParam String scopeId,
                                                        Authentication auth) {
        requireOwner(scopeType, scopeId, auth.getName());
        return ApiResponse.ok(bases.selection(scopeType, scopeId, auth.getName()));
    }

    /** Narrows an Agent / project to some bases; only its owner may. An empty list goes back to every enabled base. */
    @PutMapping(ApiPaths.KNOWLEDGE + "/selection")
    public ApiResponse<KnowledgeSelectionDto> select(@RequestBody KnowledgeSelectionDto request, Authentication auth) {
        requireOwner(request.scopeType(), request.scopeId(), auth.getName());
        return ApiResponse.ok(bases.select(request.scopeType(), request.scopeId(), request.bases(), auth.getName()));
    }

    private void requireOwner(String scopeType, String scopeId, String user) {
        if (KnowledgeSelection.AGENT.equals(KnowledgeSelection.scope(scopeType))) {
            agents.require(scopeId, user); // not found unless the caller owns it
        } else if (!user.equals(projects.get(scopeId, user).owner())) {
            throw new ForbiddenException("只有项目负责人能改项目的知识库范围");
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.KNOWLEDGE + "/bases")
    public ApiResponse<List<KnowledgeBaseDto>> bases() {
        return ApiResponse.ok(bases.list());
    }

    /** The code adapters installed, for adding a knowledge base. */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.KNOWLEDGE + "/adapters")
    public ApiResponse<List<KnowledgeAdapterDto>> adapters() {
        return ApiResponse.ok(bases.adapters());
    }

    /** Names and status only: what a normal user may filter a search by. */
    @GetMapping(ApiPaths.KNOWLEDGE + "/bases/available")
    public ApiResponse<List<KnowledgeBaseSummaryDto>> available(Authentication auth) {
        return ApiResponse.ok(bases.available(auth.getName()));
    }

    /** The company's embedding model for the built-in base's vectors. */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping(ApiPaths.KNOWLEDGE + "/embedding")
    public ApiResponse<KnowledgeEmbeddingDto> embedding() {
        return ApiResponse.ok(view());
    }

    /** Saves the embedding model; blank goes back to the default (the first embedding model the keys list). */
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.KNOWLEDGE + "/embedding")
    public ApiResponse<KnowledgeEmbeddingDto> setEmbedding(@RequestBody KnowledgeEmbeddingDto.Set request) {
        embeddings.save(request.model());
        return ApiResponse.ok(view());
    }

    /** Saves the company's own embedding service (external or self-hosted); blank goes back to its API Keys. */
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.KNOWLEDGE + "/embedding/endpoint")
    public ApiResponse<KnowledgeEmbeddingDto> setEmbeddingEndpoint(@RequestBody KnowledgeEmbeddingDto.SetEndpoint request) {
        embeddingEndpoint.save(request.url(), request.model(), request.key());
        return ApiResponse.ok(view());
    }

    private KnowledgeEmbeddingDto view() {
        var config = embeddings.config();
        var own = embeddingEndpoint == null ? java.util.Optional.<KnowledgeEmbeddingEndpoint.Config>empty()
                : embeddingEndpoint.config();
        String model = config.map(KnowledgeEmbeddingService.Config::model).orElse(embeddings.model());
        var cov = bases.vectorCoverage(config.isPresent() ? model : null);
        return new KnowledgeEmbeddingDto(config.isPresent(), model, embeddings.chosenModel(),
                embeddings.defaultModel(), embeddings.availableModels(), bases.textIndexed(), cov.total(),
                cov.embedded(), own.map(KnowledgeEmbeddingEndpoint.Config::url).orElse(null),
                own.map(KnowledgeEmbeddingEndpoint.Config::model).orElse(null), embeddings.usesBuiltin());
    }

    /** Re-indexes every file of the company now: after an index fix, lost chunks or many failures. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(ApiPaths.KNOWLEDGE + "/reindex")
    public ApiResponse<Map<String, Integer>> reindexFiles() {
        FileKnowledgeIndex.Report r = fileIndex == null ? new FileKnowledgeIndex.Report(0, 0) : fileIndex.rebuild();
        return ApiResponse.ok(Map.of("reindexed", r.reindexed(), "removed", r.removed()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(ApiPaths.KNOWLEDGE + "/bases")
    public ApiResponse<KnowledgeBaseDto> create(@RequestBody CreateKnowledgeBaseRequest request, Authentication auth) {
        return ApiResponse.ok(bases.create(request, auth.getName()));
    }

    /** Handshake and list tools as the administrator; the outcome is stored as the base's health. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(ApiPaths.KNOWLEDGE + "/bases/{id}/test")
    public ApiResponse<KnowledgeBaseDto> test(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(bases.test(id, auth.getName()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(ApiPaths.KNOWLEDGE + "/bases/{id}")
    public ApiResponse<KnowledgeBaseDto> update(@PathVariable String id,
                                                @RequestBody UpdateKnowledgeBaseRequest request, Authentication auth) {
        return ApiResponse.ok(bases.update(id, request, auth.getName()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping(ApiPaths.KNOWLEDGE + "/bases/{id}")
    public ApiResponse<Void> delete(@PathVariable String id, Authentication auth) {
        bases.delete(id, auth.getName());
        return ApiResponse.empty();
    }

    @GetMapping(ApiPaths.KNOWLEDGE + "/auth")
    public ApiResponse<List<KnowledgeAuthDto>> auths(Authentication auth) {
        return ApiResponse.ok(bases.auths(auth.getName()));
    }

    /**
     * Starts the caller's own OAuth sign-in to a knowledge base. Reached by full-page navigation, so every outcome is
     * a redirect: to the provider, or back to the Knowledge page with a flag the page shows.
     */
    @GetMapping(ApiPaths.KNOWLEDGE + "/bases/{id}/oauth/authorize")
    public ResponseEntity<Void> oauthStart(@PathVariable String id, Authentication auth, HttpServletRequest request) {
        try {
            return redirect(oauth.authorizeUrl(id, auth.getName(), appUrl.base(request)));
        } catch (KnowledgeOAuthException e) {
            return redirect(back("kn_oauth_error", e.code()));
        }
    }

    @GetMapping(KnowledgeOAuthService.CALLBACK_PATH)
    public ResponseEntity<Void> oauthCallback(@RequestParam(required = false) String code,
                                              @RequestParam(required = false) String state,
                                              @RequestParam(required = false) String error,
                                              Authentication auth) {
        if (error != null && !error.isBlank()) {
            return redirect(back("kn_oauth_error", error));
        }
        try {
            return redirect(back("kn_oauth", oauth.callback(code, state, auth.getName())));
        } catch (KnowledgeOAuthException e) {
            return redirect(back("kn_oauth_error", e.code()));
        }
    }

    private static ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(location)).build();
    }

    /** Back into the app, relative so it lands on whatever host the browser used. */
    private static String back(String key, String value) {
        return "/?" + key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8) + "#knowledge";
    }

    /** Stores the caller's own key for a base that asks for authorisation; the key is encrypted and not returned. */
    @PostMapping(ApiPaths.KNOWLEDGE + "/bases/{id}/authorize")
    public ApiResponse<KnowledgeAuthDto> authorize(@PathVariable String id,
                                                   @RequestBody AuthorizeKnowledgeBaseRequest request,
                                                   Authentication auth) {
        return ApiResponse.ok(bases.authorize(id, auth.getName(), request));
    }

    @DeleteMapping(ApiPaths.KNOWLEDGE + "/bases/{id}/authorize")
    public ApiResponse<Void> revoke(@PathVariable String id, Authentication auth) {
        bases.revoke(id, auth.getName());
        return ApiResponse.empty();
    }

    @GetMapping(ApiPaths.KNOWLEDGE + "/search")
    public ApiResponse<KnowledgeSearchResultDto> search(@RequestParam String q,
                                                        @RequestParam(required = false) String bases,
                                                        @RequestParam(required = false) String types,
                                                        @RequestParam(defaultValue = "8") int limit,
                                                        Authentication auth) {
        KnowledgeSearchResult result = search.search(new KnowledgeSearchQuery(q, csv(bases), csv(types),
                auth.getName(), null, null, limit));
        return ApiResponse.ok(new KnowledgeSearchResultDto(
                result.hits().stream().map(h -> new KnowledgeSearchResultDto.Hit(h.base(), h.baseName(), h.type(),
                        h.ref(), h.title(), h.locator(), h.snippet(), h.url(), h.updatedAt(), h.score(),
                        h.sourceId(), h.more().stream().map(m -> new KnowledgeSearchResultDto.Hit.Segment(m.ref(),
                                m.locator(), m.snippet())).toList())).toList(),
                result.bases(),
                result.unavailable().stream()
                        .map(u -> new KnowledgeSearchResultDto.Unavailable(u.base(), u.reason())).toList()));
    }

    private static List<String> csv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
