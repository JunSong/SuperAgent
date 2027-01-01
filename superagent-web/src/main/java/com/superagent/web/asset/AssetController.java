package com.superagent.web.asset;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.PageResult;
import com.superagent.api.asset.AssetDto;
import com.superagent.api.asset.AssetSummaryDto;
import com.superagent.assets.AssetCatalogService;
import com.superagent.core.asset.AssetSyncState;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The company asset ledger. Scope is the caller's; administrators see every row's metadata. */
@RestController
public class AssetController {

    private final AssetCatalogService assets;

    public AssetController(AssetCatalogService assets) {
        this.assets = assets;
    }

    @GetMapping(ApiPaths.ASSETS)
    public ApiResponse<PageResult<AssetDto>> list(@RequestParam(required = false) String kind,
                                                  @RequestParam(required = false) String layer,
                                                  @RequestParam(required = false) String projectId,
                                                  @RequestParam(required = false) String owner,
                                                  @RequestParam(required = false) String status,
                                                  @RequestParam(required = false) String q,
                                                  @RequestParam(required = false) Integer page,
                                                  @RequestParam(required = false) Integer size,
                                                  Authentication auth) {
        return ApiResponse.ok(assets.list(auth.getName(), kind, layer, projectId, owner, status, q, page, size));
    }

    @GetMapping(ApiPaths.ASSETS + "/summary")
    public ApiResponse<AssetSummaryDto> summary(Authentication auth) {
        return ApiResponse.ok(assets.summary(auth.getName()));
    }

    @GetMapping(ApiPaths.ASSETS + "/{id}")
    public ApiResponse<AssetDto> get(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(assets.get(auth.getName(), id));
    }

    @PostMapping(ApiPaths.ASSETS + "/reconcile")
    public ApiResponse<AssetSyncState> reconcile(Authentication auth) {
        return ApiResponse.ok(assets.reconcile(auth.getName()));
    }
}
