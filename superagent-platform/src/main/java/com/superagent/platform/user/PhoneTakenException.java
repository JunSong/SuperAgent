package com.superagent.platform.user;

import com.superagent.core.error.ConflictException;

/** The phone number already belongs to another user (in any company); mapped to HTTP 409. */
public class PhoneTakenException extends ConflictException {
    public PhoneTakenException(String phone) {
        super("该手机号已被其他用户使用：" + phone);
    }
}
