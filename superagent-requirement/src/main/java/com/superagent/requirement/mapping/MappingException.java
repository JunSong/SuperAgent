package com.superagent.requirement.mapping;

import com.superagent.core.error.ConflictException;

/**
 * A mapping that cannot be used as written: a missing required operation, an unknown placeholder, arguments the
 * tool's schema rejects, a path it cannot read, an answer that is not structured data.
 */
public class MappingException extends ConflictException {

    public MappingException(String message) {
        super(message);
    }
}
