package com.superagent.core.quota;

import java.util.Map;

/**
 * Each person's own monthly limit (overriding the company default) and which reminders they've had this month.
 * Limits are USD; {@link #UNLIMITED} means no limit for that person.
 */
public interface UserQuotaStore {

    double UNLIMITED = -1;

    /** Everyone with a limit of their own: user id → USD (or {@link #UNLIMITED}). */
    Map<String, Double> limits();

    /** Sets {@code userId}'s own limit; null goes back to the company default. */
    void setLimit(String userId, Double usd);

    /** Records that {@code userId} was told about reaching {@code percent} in {@code month} (yyyy-MM); false if already told. */
    boolean markReminded(String userId, String month, int percent);
}
