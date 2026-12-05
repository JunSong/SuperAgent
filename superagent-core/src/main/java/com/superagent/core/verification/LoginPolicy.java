package com.superagent.core.verification;

import java.time.Duration;

/** The sign-in settings the verification codes follow. The login configuration page supplies a bean; without one these defaults apply. */
public interface LoginPolicy {

    LoginPolicy DEFAULTS = new LoginPolicy() { };

    default boolean passwordEnabled() {
        return true;
    }

    default boolean phoneEnabled() {
        return false;
    }

    default Duration codeTtl() {
        return Duration.ofMinutes(5);
    }

    default Duration resendInterval() {
        return Duration.ofSeconds(60);
    }

    default int dailyLimit() {
        return 10;
    }
}
