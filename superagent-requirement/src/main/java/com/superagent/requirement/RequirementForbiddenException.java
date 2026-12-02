package com.superagent.requirement;

import com.superagent.core.error.ForbiddenException;

public class RequirementForbiddenException extends ForbiddenException {

    public RequirementForbiddenException(String message) {
        super(message);
    }
}
