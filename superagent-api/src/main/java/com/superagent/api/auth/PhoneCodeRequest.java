package com.superagent.api.auth;

/** Request body for {@code POST /api/v1/auth/phone/code}. */
public record PhoneCodeRequest(String phone) {
}
