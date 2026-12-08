package com.superagent.core.user;

import com.superagent.core.error.ConflictException;

/** An external identity that is already bound, either to this employee or to someone else in the company. */
public class IdentityAlreadyBoundException extends ConflictException {

    public IdentityAlreadyBoundException(String message) {
        super(message);
    }
}