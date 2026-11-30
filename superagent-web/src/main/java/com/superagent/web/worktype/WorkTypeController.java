package com.superagent.web.worktype;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.worktype.WorkTypeDto;
import com.superagent.worktypes.WorkTypeService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The Work types page: read only. Work types are made and changed in a chat, by the agent, with the user. */
@RestController
public class WorkTypeController {

    private final WorkTypeService workTypes;

    public WorkTypeController(WorkTypeService workTypes) {
        this.workTypes = workTypes;
    }

    @GetMapping(ApiPaths.WORK_TYPES)
    public ApiResponse<List<WorkTypeDto>> list(Authentication auth) {
        return ApiResponse.ok(workTypes.list(auth.getName()));
    }
}
