package com.superagent.core.requirement;

import java.util.List;
import java.util.Optional;

/**
 * Where a project's requirements live: built in, or an external tool reached through a connector. The board, the
 * agent tools, the to-do conversion and autonomous advancement all go through this, so another tool is one more
 * implementation (a bean), nothing else. What's ours alone — task links, tags, the progress record — is kept by the
 * requirement service for any source, keyed by {@link Requirement#ref()}.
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

    /** Stable key a project's binding stores: "builtin", "jira", … */
    String key();

    /** Shown in the project settings. */
    String label();

    Capabilities capabilities();

    /** Every requirement of the project in this source, deleted ones left out. */
    List<Requirement> list(SourceBinding binding);

    Optional<Requirement> get(SourceBinding binding, String key);

    Requirement create(SourceBinding binding, Draft draft);

    /** Saves the requirement as given (content, status, needs-you, approval); returns it as stored. */
    Requirement save(SourceBinding binding, Requirement requirement);

    /** Takes it out of the list (a rejected proposal). */
    void delete(SourceBinding binding, String key);

    /** {@code approval}: knows "waiting for approval"; {@code autonomous}: agents may advance it on their own. */
    record Capabilities(boolean create, boolean edit, boolean approval, boolean autonomous) {
    }

    /** A new requirement: what a person or agent wrote, and how it came. */
    record Draft(String title, String description, RequirementPriority priority, RequirementOrigin origin,
                 boolean approved, String owner, String createdBy) {
    }

    /** A project's chosen source; for an external one, which connector and which of its projects. */
    record SourceBinding(String projectId, String sourceKey, String connectorId, String externalProject) {

        public static SourceBinding builtin(String projectId) {
            return new SourceBinding(projectId, BUILTIN, null, null);
        }
    }
}
