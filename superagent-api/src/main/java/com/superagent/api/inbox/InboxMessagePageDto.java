package com.superagent.api.inbox;

import java.util.List;

/** A page of received messages, newest first, with what paging needs. */
public record InboxMessagePageDto(List<InboxMessageDto> items, long total, int page, int size) {
}
