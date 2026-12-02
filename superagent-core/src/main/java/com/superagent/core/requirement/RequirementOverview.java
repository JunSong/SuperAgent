package com.superagent.core.requirement;

import java.util.Optional;

/**
 * A short view of a project's requirements for the prompt of an agent working in it: what's open, what waits on a
 * person, how to work with them. Empty outside a project. Absent where requirements aren't wired.
 */
public interface RequirementOverview {

    Optional<String> forAgent(String agentId, String user);
}
