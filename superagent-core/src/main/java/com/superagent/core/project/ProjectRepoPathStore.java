package com.superagent.core.project;

import java.util.Map;

/**
 * Where each project member keeps a project's repository on their own computer (v0.4 §8): a coding task they set to
 * run there works in that checkout, in a worktree of its own. One path per company, repository and member.
 */
public interface ProjectRepoPathStore {

    /** {@code user}'s paths for the project's repositories, repository id → path. */
    Map<String, String> paths(String projectId, String user);

    /** Sets {@code user}'s path for a repository; null or blank forgets it. */
    void set(String projectId, String repoId, String user, String path);
}
