package com.superagent.api.task;

import java.util.List;

/**
 * A task's flow record for polling: its phases, the harness view the page draws (steps, checks, review) and, for a
 * general task, its own last summary. Deliberately without the event stream and messages: a running task's page
 * refreshes this every few seconds, and pulling the whole detail each time is what made it slow.
 */
public record TaskStateDto(List<TaskPhaseDto> phases, HarnessDto harness, String generalReply) {
}
