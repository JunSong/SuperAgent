package com.superagent.api.auth;

/** Public sign-in switches for the login page. */
public record LoginOptionsDto(boolean passwordEnabled, boolean phoneEnabled) {
}
