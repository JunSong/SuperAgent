package com.superagent.requirement;

import com.superagent.core.error.NotFoundException;

public class RequirementNotFoundException extends NotFoundException {

    public RequirementNotFoundException(String key) {
        super("没有需求 " + key);
    }
}
