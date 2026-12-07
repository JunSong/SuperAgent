package com.superagent.api.worker;

import java.time.Instant;

/** A binding code for the employee's own computer: shown once, works until {@code expiresAt}, binds one computer. */
public record BindingCodeDto(String code, Instant expiresAt) {
}
