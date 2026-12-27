package com.superagent.core.requirement;

import java.util.List;
import java.util.Optional;

/**
 * Where a project's requirements live: SuperAgent's own database. What's ours alone — task links, tags, the progress
 * record — is kept by the requirement service, keyed by {@link Requirement#ref()}.
 */
public interface RequirementSource {

    String BUILTIN = "builtin";
    String POOL_SCOPE = "";

    static String scopeOf(String projectId) {
        return projectId == null ? POOL_SCOPE : projectId;
    }

    static String projectOf(String scopeId) {
        return POOL_SCOPE.equals(scopeId) ? null : scopeId;
    }

    /** Stable key a project's binding stores: "builtin". */
    String key();

    /** Every requirement of the project, deleted ones left out. */
    List<Requirement> list(SourceBinding binding);

    Optional<Requirement> get(SourceBinding binding, String key);

    Requirement create(SourceBinding binding, Draft draft);

    /** Saves the requirement as given (content, status, needs-you, approval); returns it as stored. */
    Requirement save(SourceBinding binding, Requirement requirement);

    /** Takes it out of the list (a rejected proposal). */
    void delete(SourceBinding binding, String key);

    /** A new requirement: what a person or agent wrote, and how it came. {@code parentRef}: parent key, or null. */
    record Draft(String title, String description, String pagePrd, RequirementPriority priority, RequirementOrigin origin,
                 boolean approved, String owner, String createdBy, String parentRef) {

        public Draft(String title, String description, String pagePrd, RequirementPriority priority,
                     RequirementOrigin origin, boolean approved, String owner, String createdBy) {
            this(title, description, pagePrd, priority, origin, approved, owner, createdBy, null);
        }
    }

    /** Which project the requirements belong to. */
    record SourceBinding(String projectId) {

        public static SourceBinding builtin(String projectId) {
            return new SourceBinding(projectId);
        }
    }
}
