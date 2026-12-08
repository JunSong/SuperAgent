package com.superagent.api.user;

/** An administrator binding an external account to an employee; the display name is optional. */
public record SaveUserIdentityRequest(String provider, String externalId, String displayName) {
}