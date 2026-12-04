package com.superagent.core.requirement;

import java.util.List;
import java.util.Optional;

/**
 * Where a project's requirements live: built in, or an external tool reached through a connector. The board, the
 * agent tools, the to-do conversion and autonomous advancement all go through this, so another tool is one more
 * implementation (a bean), nothing else. What's ours alone — task links, tags, the progress record — is kept by the
 * requirement service for any source, keyed by {@link Requirement#ref()}.
 *
 * <p>{@code viewer} in the binding is the person on whose behalf a call happens: an external source reads with that
 * person's own authorization first and falls back to the company's, and writes only with the person's own.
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

    /** Stable key a project's binding stores: "builtin", "mcp", … */
    String key();

    /** Shown in the project settings. */
    String label();

    Capabilities capabilities();

    /** Every requirement of the project in this source, deleted ones left out. */
    Listing list(SourceBinding binding);

    Optional<Requirement> get(SourceBinding binding, String key);

    Requirement create(SourceBinding binding, Draft draft);

    /** Saves the requirement as given (content, status, needs-you, approval); returns it as stored. */
    Requirement save(SourceBinding binding, Requirement requirement);

    /** Takes it out of the list (a rejected proposal). */
    void delete(SourceBinding binding, String key);

    /**
     * One read: the requirements, and whether the answer is only the last thing we fetched ({@code stale}, with a
     * {@code note} saying why) or cut off at the source's limit ({@code truncated}).
     */
    record Listing(List<Requirement> requirements, boolean stale, boolean truncated, String note) {

        public Listing {
            requirements = requirements == null ? List.of() : List.copyOf(requirements);
        }

        public static Listing of(List<Requirement> requirements) {
            return new Listing(requirements, false, false, null);
        }

        public static Listing stale(List<Requirement> requirements, String note) {
            return new Listing(requirements, true, false, note);
        }

        public static Listing truncated(List<Requirement> requirements) {
            return new Listing(requirements, false, true, null);
        }
    }

    /** {@code approval}: knows "waiting for approval"; {@code autonomous}: agents may advance it on their own. */
    record Capabilities(boolean create, boolean edit, boolean approval, boolean autonomous) {
    }

    /** A new requirement: what a person or agent wrote, and how it came. */
    record Draft(String title, String description, RequirementPriority priority, RequirementOrigin origin,
                 boolean approved, String owner, String createdBy) {
    }

    /**
     * Which of the source's projects this project corresponds to. The source itself (and its connector) is one
     * per company, kept in {@link RequirementSourceConfig}; a project only picks the other side's project.
     * {@code externalProjectLabel}: how that project is named there, for display.
     */
    record SourceBinding(String projectId, String externalProject, String externalProjectLabel, String viewer) {

        public SourceBinding(String projectId, String externalProject, String externalProjectLabel) {
            this(projectId, externalProject, externalProjectLabel, null);
        }

        public static SourceBinding builtin(String projectId) {
            return new SourceBinding(projectId, null, null, null);
        }

        public SourceBinding withViewer(String who) {
            return new SourceBinding(projectId, externalProject, externalProjectLabel, who);
        }
    }
}
