package com.superagent.worktypes;

/** A work type's text has a mistake; the message says what to fix. */
public class WorkTypeException extends IllegalArgumentException {

    public WorkTypeException(String name, String why) {
        super("工作类型「" + name + "」写得不对：" + why);
    }
}
