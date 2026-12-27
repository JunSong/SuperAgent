package com.superagent.core.inbox;

import java.util.List;

/** One page of received messages, newest first, with what paging needs. */
public record InboxMessagePage(List<InboxEvent> items, long total, int page, int size) {
}
