package com.superagent.plugin.api;

import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.Task;

import java.util.List;
import java.util.Optional;

/**
 * What the platform offers a plugin's beans outside a task run (its chat tools, its precheck): the company's settings
 * for the plugin, the people's authorizations, the project an agent is in, their tasks of a kind. Within a run, the
 * {@link HarnessHost} has the same and more.
 */
public interface PlatformServices {

    /** The company's value of one of the plugin's settings, or the setting's default. */
    String setting(String kind, String key);

    /** Directories (real paths) a local repository must sit under, as the company's admin set them; empty = none. */
    List<java.nio.file.Path> localRoots();

    /** The owner's token for a connector they authorized (GitHub, GitLab), if any. */
    Optional<String> connectorToken(String connectorId, String owner);

    /** The site the owner's authorization of a connector is bound to (GitLab: the address its token was made on). */
    Optional<String> connectorSite(String connectorId, String owner);

    /** Repositories of the project the agent is the lead of (empty when none). */
    List<ProjectRepo> projectRepos(String agentId);

    /** The owner's tasks of this kind, newest first. */
    List<Task> tasksOf(String owner, String kind);
}
