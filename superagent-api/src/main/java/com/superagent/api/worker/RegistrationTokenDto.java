package com.superagent.api.worker;

/** The platform's new registration token: shown this once, never again (only its hash is kept). */
public record RegistrationTokenDto(String token) {
}
