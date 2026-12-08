package com.superagent.core.user;

import java.util.List;
import java.util.Optional;

/** External identities bound to the current company's employees; every call is scoped to it. */
public interface UserIdentityStore {

    List<UserIdentity> listByUser(String userId);

    /** The identity bound to this external account, if any. */
    Optional<UserIdentity> find(String provider, String externalId);

    /** Inserts a new binding; an already bound identity or provider fails rather than being replaced. */
    void save(UserIdentity identity);

    /** Removes the identity this employee has at this provider; whether a row was removed. */
    boolean delete(String userId, String provider);

    void deleteByUser(String userId);
}