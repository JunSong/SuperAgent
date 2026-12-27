package com.superagent.core.inbox;

import java.time.Instant;

/** What to list from the received messages: a time window, one person, and the page (1-based). */
public record InboxMessageQuery(Instant from, Instant to, String owner, int page, int size) {
}
