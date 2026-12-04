package com.superagent.core.advancement;

/** What is being advanced. Only tasks are advanced now; the rest are the same loop's later work items. */
public enum WorkItemType {
    TASK,
    REQUIREMENT,
    TODO,
    EVENT_CLUSTER
}
