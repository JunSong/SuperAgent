package com.superagent.core.requirement;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What SuperAgent keeps about a requirement whatever its source: the tasks done for it, its tags and its progress
 * record. Keyed by {@link Requirement#ref()} within a scope. Scoped to the current company.
 */
public interface RequirementTrailStore {

    /** One line of the progress record: what was done, why, by whom, for which task. */
    record Event(String id, String scopeId, String ref, String action, String detail, String reason, String taskId,
                 String actor, Instant at) {
    }

    /** A tag and whether a person set it (an agent never removes those). */
    record Tag(String tag, boolean byPerson) {
    }

    /** A task done for a requirement. */
    record TaskLink(String taskId, String scopeId, String ref) {
    }

    void linkTask(String taskId, String scopeId, String ref);

    /** The requirements the task serves, in the order they were linked. */
    List<TaskLink> requirementsOf(String taskId);

    /** Task ids of the requirement, oldest first. */
    List<String> tasks(String scopeId, String ref);

    /** ref → task ids, for a whole scope (one query for a board). */
    Map<String, List<String>> tasksByRequirement(String scopeId);

    List<Tag> tags(String scopeId, String ref);

    /** ref → tags, for a whole scope. */
    Map<String, List<Tag>> tagsByRequirement(String scopeId);

    void setTags(String scopeId, String ref, List<Tag> tags);

    /**
     * Moves everything keyed by {@code fromRef} onto {@code toRef}: a proposal stored here first, then created in an
     * external tool, keeps its tasks, tags and record under the external ref.
     */
    void repoint(String scopeId, String fromRef, String toRef);

    void append(Event event);

    List<Event> events(String scopeId, String ref);
}
