package com.superagent.core.user;

import java.util.List;
import java.util.Optional;

/** Persistence SPI for provisioned users. The active backend is chosen in superagent-storage. */
public interface UserStore {

    List<User> listUsers();

    Optional<User> findById(String id);

    Optional<User> findByUsername(String username);

    /** The user in the current company with this stored-form number; empty also when another company has it. */
    Optional<User> findByPhone(String phone);

    /**
     * Whether any company has the number under another user. Phone numbers are unique across the platform, so an
     * admin saving one must be told when it is taken; used for that check only, never to find a user.
     */
    default boolean phoneInUse(String phone, String exceptUserId) {
        return findByPhone(phone).filter(u -> !u.id().equals(exceptUserId)).isPresent();
    }

    Optional<User> findByExternalId(String externalId);

    /** Inserts or replaces the user by id. */
    User save(User user);

    void delete(String id);
}
