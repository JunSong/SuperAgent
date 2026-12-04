package com.superagent.web.requirement;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.error.ForbiddenException;
import com.superagent.requirement.RequirementSourceAdminService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Where the company's requirements live: the administrator sets up and confirms the external tool's mapping. */
@RestController
public class RequirementSourceAdminController {

    private final RequirementSourceAdminService service;

    public RequirementSourceAdminController(RequirementSourceAdminService service) {
        this.service = service;
    }

    @GetMapping(ApiPaths.ADMIN_REQUIREMENT_SOURCE)
    public ApiResponse<RequirementDtos.AdminSource> view(Authentication auth) {
        requireAdmin(auth);
        return ApiResponse.ok(service.view());
    }

    @PutMapping(ApiPaths.ADMIN_REQUIREMENT_SOURCE)
    public ApiResponse<RequirementDtos.AdminSource> save(@RequestBody RequirementDtos.SourceDraft body,
                                                         Authentication auth) {
        requireAdmin(auth);
        return ApiResponse.ok(service.save(body));
    }

    @PostMapping(ApiPaths.ADMIN_REQUIREMENT_SOURCE + "/discover")
    public ApiResponse<RequirementDtos.Discovered> discover(@RequestBody RequirementDtos.SourceDraft body,
                                                            Authentication auth) {
        requireAdmin(auth);
        return ApiResponse.ok(service.discover(body == null ? null : body.connectorId(), auth.getName()));
    }

    @PostMapping(ApiPaths.ADMIN_REQUIREMENT_SOURCE + "/trial")
    public ApiResponse<RequirementDtos.TrialResult> trial(@RequestBody RequirementDtos.Trial body, Authentication auth) {
        requireAdmin(auth);
        return ApiResponse.ok(service.trial(body, auth.getName()));
    }

    @PostMapping(ApiPaths.ADMIN_REQUIREMENT_SOURCE + "/confirm")
    public ApiResponse<RequirementDtos.AdminSource> confirm(@RequestBody RequirementDtos.Trial body,
                                                            Authentication auth) {
        requireAdmin(auth);
        return ApiResponse.ok(service.confirm(body, auth.getName()));
    }

    private static void requireAdmin(Authentication auth) {
        if (auth == null || auth.getAuthorities().stream().noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            throw new ForbiddenException("只有管理员能配置需求来源");
        }
    }
}
