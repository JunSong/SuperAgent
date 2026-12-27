package com.superagent.web.org;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.org.OrgDepartmentDto;
import com.superagent.api.org.OrgMemberDto;
import com.superagent.api.org.OrgOverviewDto;
import com.superagent.api.org.OrgRequests;
import com.superagent.api.org.OrgSuiteDto;
import com.superagent.core.org.OrgSyncRun;
import com.superagent.event.orgsync.OrgSyncService;
import com.superagent.platform.org.OrgService;
import com.superagent.platform.org.OrgSuiteService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * The organisation pages, administrators only (see SecurityConfig): the department tree with everyone in it,
 * sync history and the office suite the tree follows.
 */
@RestController
@RequestMapping(ApiPaths.ORG)
@PreAuthorize("hasRole('ADMIN')")
public class OrgAdminController {

    private final OrgService org;
    private final OrgSuiteService suite;
    private final OrgSyncService sync;

    public OrgAdminController(OrgService org, OrgSuiteService suite, OrgSyncService sync) {
        this.org = org;
        this.suite = suite;
        this.sync = sync;
    }

    @GetMapping
    public ApiResponse<OrgOverviewDto> overview() {
        return ApiResponse.ok(org.overview());
    }

    @GetMapping("/members")
    public ApiResponse<List<OrgMemberDto>> members() {
        return ApiResponse.ok(org.members(null));
    }

    @PutMapping("/members/{userId}")
    public ApiResponse<OrgMemberDto> updateMember(@PathVariable String userId,
                                                  @RequestBody OrgRequests.SaveMember request,
                                                  Authentication authentication) {
        return ApiResponse.ok(org.updateMember(userId, request, actor(authentication)));
    }

    @PostMapping("/members/{userId}/departments/{departmentId}")
    public ApiResponse<OrgMemberDto> addToDepartment(@PathVariable String userId, @PathVariable String departmentId) {
        return ApiResponse.ok(org.addToDepartment(userId, departmentId));
    }

    @PostMapping("/departments")
    public ApiResponse<OrgDepartmentDto> createDepartment(@RequestBody OrgRequests.SaveDepartment request) {
        return ApiResponse.ok(org.createDepartment(request));
    }

    @PutMapping("/departments/{id}")
    public ApiResponse<OrgDepartmentDto> updateDepartment(@PathVariable String id,
                                                          @RequestBody OrgRequests.SaveDepartment request) {
        return ApiResponse.ok(org.updateDepartment(id, request));
    }

    @DeleteMapping("/departments/{id}")
    public ApiResponse<Void> deleteDepartment(@PathVariable String id) {
        org.deleteDepartment(id);
        return ApiResponse.empty();
    }

    @GetMapping("/suite")
    public ApiResponse<OrgSuiteDto> suite() {
        return ApiResponse.ok(suite.get());
    }

    @PutMapping("/suite")
    public ApiResponse<OrgSuiteDto> saveSuite(@RequestBody OrgSuiteDto.Save request) {
        return ApiResponse.ok(suite.save(request));
    }

    @GetMapping("/sync/runs")
    public ApiResponse<List<OrgSyncRun>> syncRuns(@RequestParam(defaultValue = "10") int limit) {
        return ApiResponse.ok(sync.recent(Math.max(1, Math.min(limit, 50))));
    }

    @PostMapping("/sync")
    public ApiResponse<OrgSyncRun> runSync() {
        return ApiResponse.ok(sync.sync());
    }

    private static String actor(Authentication authentication) {
        return authentication == null ? null : authentication.getName();
    }
}
