package com.superagent.web.requirement;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.requirement.RequirementService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** A project's requirement space: the board, one requirement, a person's actions on it, and where it lives. */
@RestController
public class RequirementController {

    private static final String BASE = ApiPaths.PROJECTS + "/{projectId}/requirements";

    private final RequirementService requirements;

    public RequirementController(RequirementService requirements) {
        this.requirements = requirements;
    }

    @GetMapping({BASE, ApiPaths.REQUIREMENTS})
    public ApiResponse<RequirementDtos.Board> board(@PathVariable(required = false) String projectId,
            @RequestParam(name = "project", required = false) String project, Authentication auth) {
        projectId = scopeProject(projectId, project);
        return ApiResponse.ok(requirements.board(projectId, auth.getName()));
    }

    @PostMapping({BASE, ApiPaths.REQUIREMENTS})
    public ApiResponse<RequirementDtos.Detail> create(@PathVariable(required = false) String projectId,
            @RequestParam(name = "project", required = false) String project, @RequestBody RequirementDtos.Create body,
                                                      Authentication auth) {
        projectId = scopeProject(projectId, project);
        var r = requirements.create(projectId, auth.getName(), auth.getName(), body, RequirementOrigin.MANUAL, false);
        return ApiResponse.ok(requirements.detail(projectId, r.key(), auth.getName()));
    }

    @GetMapping({BASE + "/{key}", ApiPaths.REQUIREMENTS + "/{key}"})
    public ApiResponse<RequirementDtos.Detail> detail(@PathVariable(required = false) String projectId,
            @RequestParam(name = "project", required = false) String project, @PathVariable String key,
                                                      Authentication auth) {
        projectId = scopeProject(projectId, project);
        return ApiResponse.ok(requirements.detail(projectId, key, auth.getName()));
    }

    @PatchMapping({BASE + "/{key}", ApiPaths.REQUIREMENTS + "/{key}"})
    public ApiResponse<RequirementDtos.Detail> update(@PathVariable(required = false) String projectId,
            @RequestParam(name = "project", required = false) String project, @PathVariable String key,
                                                      @RequestBody RequirementDtos.Update body, Authentication auth) {
        projectId = scopeProject(projectId, project);
        requirements.update(projectId, key, auth.getName(), auth.getName(), body);
        return ApiResponse.ok(requirements.detail(projectId, key, auth.getName()));
    }

    @PostMapping({BASE + "/{key}/{action}", ApiPaths.REQUIREMENTS + "/{key}/{action}"})
    public ApiResponse<RequirementDtos.Detail> act(@PathVariable(required = false) String projectId,
            @RequestParam(name = "project", required = false) String project, @PathVariable String key,
                                                   @PathVariable String action, @RequestBody(required = false) RequirementDtos.Action body,
                                                   Authentication auth) {
        projectId = scopeProject(projectId, project);
        requirements.act(projectId, key, auth.getName(), action, body == null ? null : body.note());
        return "reject".equals(action) || "delete".equals(action) ?ApiResponse.ok(null) : ApiResponse.ok(requirements.detail(projectId, key, auth.getName()));
    }

    private static String scopeProject(String pathProject, String queryProject) {
        if (pathProject != null) {
            return pathProject;
        }
        return queryProject == null || queryProject.isBlank() ? null : queryProject.strip();
    }

    @GetMapping(ApiPaths.PROJECTS + "/{projectId}/requirement-source")
    public ApiResponse<RequirementDtos.Binding> source(@PathVariable String projectId, Authentication auth) {
        return ApiResponse.ok(requirements.binding(projectId, auth.getName()));
    }

    /** The external tool's projects, for the picker; empty when it has no such tool. */
    @GetMapping(ApiPaths.PROJECTS + "/{projectId}/requirement-source/external-projects")
    public ApiResponse<List<RequirementDtos.ExternalOption>> externalProjects(@PathVariable String projectId,
                                                                              Authentication auth) {
        return ApiResponse.ok(requirements.externalProjects(projectId, auth.getName()));
    }

    @PutMapping(ApiPaths.PROJECTS + "/{projectId}/requirement-source")
    public ApiResponse<RequirementDtos.Binding> setSource(@PathVariable String projectId, @RequestBody RequirementDtos.Binding body,
                                                          Authentication auth) {
        return ApiResponse.ok(requirements.setBinding(projectId, auth.getName(), body));
    }

    @GetMapping(ApiPaths.REQUIREMENT_SOURCES)
    public ApiResponse<List<RequirementDtos.Source>> sources() {
        return ApiResponse.ok(requirements.sourceChoices());
    }
}
