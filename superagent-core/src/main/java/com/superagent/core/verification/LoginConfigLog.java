package com.superagent.core.verification;

import java.time.Instant;

/** One item changed on a company's login configuration page. */
public record LoginConfigLog(
        String id,
        String actor,
        String field,
        String oldValue,
        String newValue,
        Instant changedAt) {
}
