package com.superagent.core.user;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Persistence SPI for provisioned users. The active backend is chosen in superagent-storage. */
public interface UserStore {

    /** A user together with the company they belong to, returned by the unauthenticated phone sign-in lookup. */
    record PhoneAccount(String companyId, User user) {
    }

    List<User> listUsers();

    Optional<User> findById(String id);

    Optional<User> findByUsername(String username);

    /** The user in the current company with this stored-form number; empty also when another company has it. */
    Optional<User> findByPhone(String phone);

    /**
     * Resolves a stored-form phone number across companies for phone sign-in (phone numbers are globally unique).
     */
    default Optional<PhoneAccount> findByPhoneGlobal(String phone) {
        return Optional.empty();
    }

    /** Records how the user most recently signed in ({@code "password"} or {@code "phone"}). */
    default void recordLastLoginMethod(String userId, String method) {
    }

    /** The most recent sign-in method for one user in the current company, if known. */
    default Optional<String> lastLoginMethod(String userId) {
        return Optional.empty();
    }

    /** Most recent sign-in methods keyed by user id in the current company. */
    default Map<String, String> lastLoginMethods() {
        return Map.of();
    }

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
