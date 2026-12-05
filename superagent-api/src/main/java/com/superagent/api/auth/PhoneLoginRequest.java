package com.superagent.api.auth;

/** Request body for {@code POST /api/v1/auth/phone/login}. */
public record PhoneLoginRequest(String phone, String code) {
}
