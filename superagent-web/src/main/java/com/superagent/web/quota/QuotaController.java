package com.superagent.web.quota;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.quota.QuotaDto;
import com.superagent.core.quota.UserQuotaStore;
import com.superagent.platform.quota.UserQuotaService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Each person's monthly quota: their own progress, and (admins, under /admin) everyone's, set one by one. */
@RestController
public class QuotaController {

    private final UserQuotaService quotas;

    public QuotaController(UserQuotaService quotas) {
        this.quotas = quotas;
    }

    @GetMapping(ApiPaths.V1 + "/me/quota")
    public ApiResponse<QuotaDto> mine(Authentication auth) {
        return ApiResponse.ok(dto(quotas.status(auth.getName())));
    }

    /** Everyone who spent this month or has a limit of their own; the rest are at $0 on the company default. */
    @GetMapping(ApiPaths.V1 + "/admin/quotas")
    public ApiResponse<List<QuotaDto>> everyone() {
        java.util.Set<String> users = new java.util.LinkedHashSet<>(quotas.spentByUser().keySet());
        users.addAll(quotas.ownLimits().keySet());
        return ApiResponse.ok(users.stream().map(u -> dto(quotas.status(u))).toList());
    }

    @PutMapping(ApiPaths.V1 + "/admin/quotas/{userId}")
    public ApiResponse<QuotaDto> set(@PathVariable String userId, @RequestBody QuotaDto.SetLimit body) {
        Double usd = Boolean.TRUE.equals(body.unlimited()) ? UserQuotaStore.UNLIMITED : body.usd();
        return ApiResponse.ok(dto(quotas.setLimit(userId, usd)));
    }

    private static QuotaDto dto(UserQuotaService.Status s) {
        return new QuotaDto(s.user(), s.usedUsd(), s.limitUsd(), s.own(), s.resetsOn(), s.percent(), s.exhausted());
    }
}
