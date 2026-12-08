package com.superagent.core.error;

/**
 * Something is already running and this must wait for it; mapped to HTTP 409 with {@link #code()} ("busy" unless a
 * module names its case, for a client to act on). Modules extend this base type, so the HTTP layer maps errors without
 * knowing every module.
 */
public class BusyException extends RuntimeException {

    private final String code;

    public BusyException(String message) {
        this("busy", message);
    }

    public BusyException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
