package com.superagent.task;

import com.superagent.core.error.ForbiddenException;

/** A colleague can see the task (they share its project) but may not do this to it. */
public class TaskForbiddenException extends ForbiddenException {
    public TaskForbiddenException(String message) {
        super(message);
    }
}
