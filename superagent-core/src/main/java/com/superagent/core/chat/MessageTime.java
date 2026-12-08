package com.superagent.core.chat;

import java.time.Instant;

/** When a message was sent and by which side: what a task's timing needs, without its text. */
public record MessageTime(MessageRole role, Instant createdAt) {
}
