package com.superagent.web.agent;

import com.superagent.agent.AgentService;
import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.worker.RunLocationDto;
import com.superagent.worker.hub.RunLocations;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** v0.4 §7: where the signed-in person runs an agent they can use: the cloud, or their own computer. Each their own. */
@RestController
public class AgentRunLocationController {

    private final AgentService agents;
    private final RunLocations locations;

    public AgentRunLocationController(AgentService agents, RunLocations locations) {
        this.agents = agents;
        this.locations = locations;
    }

    @GetMapping(ApiPaths.AGENTS + "/{id}/run-location")
    public ApiResponse<RunLocationDto> get(@PathVariable String id, Authentication auth) {
        agents.requireViewer(id, auth.getName());
        return ApiResponse.ok(new RunLocationDto(locations.forAgent(auth.getName(), id), locations.allowed()));
    }

    @PutMapping(ApiPaths.AGENTS + "/{id}/run-location")
    public ApiResponse<RunLocationDto> set(@PathVariable String id, @RequestBody RunLocationDto request, Authentication auth) {
        agents.requireViewer(id, auth.getName());
        return ApiResponse.ok(new RunLocationDto(locations.setForAgent(auth.getName(), id, request.runOn()), locations.allowed()));
    }
}
