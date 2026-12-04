package com.superagent.platform.verification;

import com.superagent.core.error.BusyException;

/** A code was not sent: too soon, too many, or the caller is limited. The message says no more than the caller may know. */
public class VerificationRejectedException extends BusyException {
    public VerificationRejectedException(String message) {
        super(message);
    }
}
