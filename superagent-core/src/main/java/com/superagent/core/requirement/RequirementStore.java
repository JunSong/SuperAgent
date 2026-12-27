package com.superagent.core.requirement;

import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/** The built-in source's requirements. Scoped to the current company. */
public interface RequirementStore {

    List<Requirement> list(String scopeId);

    Optional<Requirement> find(String scopeId, String key);

    /** Requirements waiting on a person (approve, confirm done, stuck), oldest first: what advancement may nudge. */
    default List<Requirement> needingYou(int limit) {
        return List.of();
    }

    /** Inserts or replaces by id. */
    void save(Requirement requirement);

    /** Takes it off the list (soft delete). */
    void delete(String scopeId, String key);

    /** Allocates the next number and inserts the draft atomically. */
    Requirement create(String scopeId, IntFunction<Requirement> draft);
}
