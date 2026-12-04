package com.superagent.core.user;

import java.util.regex.Pattern;

/** The one stored form of a phone number: {@code +86} and 11 digits, e.g. {@code +8613800138000}. */
public final class PhoneNumbers {

    private static final Pattern MAINLAND = Pattern.compile("1[3-9]\\d{9}");

    private PhoneNumbers() {
    }

    /** Strips spaces, dashes and brackets and adds {@code +86}; rejects anything that is not a mainland number. */
    public static String normalize(String raw) {
        String s = raw == null ? "" : raw.replaceAll("[\\s\\-()（）]", "");
        if (s.startsWith("+86")) {
            s = s.substring(3);
        } else if (s.startsWith("0086")) {
            s = s.substring(4);
        }
        if (!MAINLAND.matcher(s).matches()) {
            throw new IllegalArgumentException("手机号格式不正确，应为 11 位中国大陆手机号");
        }
        return "+86" + s;
    }
}
