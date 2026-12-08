package com.superagent.core.user;

import com.superagent.core.error.NotFoundException;

/**
 * An external account that no employee in the current company is bound to. Sign-in is refused and never provisions a
 * user; an administrator has to make the link first.
 */
public class IdentityNotLinkedException extends NotFoundException {

    public IdentityNotLinkedException(String message) {
        super(message);
    }
}