package com.superagent.web.agent;

import com.superagent.agent.AgentGroupService;
import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.agent.AgentGroupDto;
import com.superagent.api.agent.AgentGroupRequests;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The caller's own sidebar groups, and which group each agent they see is in. */
@RestController
public class AgentGroupController {

    private static final String GROUPS = ApiPaths.AGENTS + "/groups";

    private final AgentGroupService groups;

    public AgentGroupController(AgentGroupService groups) {
        this.groups = groups;
    }

    @GetMapping(GROUPS)
    public ApiResponse<List<AgentGroupDto>> list(Authentication auth) {
        return ApiResponse.ok(groups.list(auth.getName()));
    }

    @PostMapping(GROUPS)
    public ApiResponse<AgentGroupDto> create(@RequestBody AgentGroupRequests.Save request, Authentication auth) {
        return ApiResponse.ok(groups.create(auth.getName(), request.name()));
    }

    @PutMapping(GROUPS + "/order")
    public ApiResponse<Void> reorder(@RequestBody AgentGroupRequests.Order request, Authentication auth) {
        groups.reorder(auth.getName(), request.groupIds() == null ? List.of() : request.groupIds());
        return ApiResponse.ok(null);
    }

    @PutMapping(GROUPS + "/{id}")
    public ApiResponse<AgentGroupDto> rename(@PathVariable String id, @RequestBody AgentGroupRequests.Save request,
                                             Authentication auth) {
        return ApiResponse.ok(groups.rename(auth.getName(), id, request.name()));
    }

    @DeleteMapping(GROUPS + "/{id}")
    public ApiResponse<Void> delete(@PathVariable String id, Authentication auth) {
        groups.delete(auth.getName(), id);
        return ApiResponse.ok(null);
    }

    @PutMapping(ApiPaths.AGENTS + "/{agentId}/group")
    public ApiResponse<Void> place(@PathVariable String agentId, @RequestBody AgentGroupRequests.Place request,
                                   Authentication auth) {
        groups.place(auth.getName(), agentId, request.groupId());
        return ApiResponse.ok(null);
    }
}
