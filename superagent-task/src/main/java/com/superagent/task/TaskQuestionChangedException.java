package com.superagent.task;

import com.superagent.core.error.ConflictException;

/** The answer is to a question the task no longer asks (answered elsewhere, or asked anew); mapped to HTTP 409. */
public class TaskQuestionChangedException extends ConflictException {

    public TaskQuestionChangedException(boolean answered) {
        super(answered ? "这个问题已经回复过了" : "任务的问题已经更新，请看最新的内容再回复");
    }
}
