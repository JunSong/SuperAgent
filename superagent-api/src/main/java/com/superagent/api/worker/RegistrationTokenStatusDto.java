package com.superagent.api.worker;

import java.time.Instant;

/** The registration token in use, without the token: when it was made (null: none yet). */
public record RegistrationTokenStatusDto(Instant createdAt) {
}
