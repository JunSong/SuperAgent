package com.superagent.task;

import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.platform.connector.ConnectorService;
import com.superagent.plugin.api.PlatformServices;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** The platform as the plugins' beans see it outside a task run. */
@Component
public class TaskPlatformServices implements PlatformServices {

    private final PluginSettings settings;
    private final TaskStore tasks;
    private ConnectorService connectors; // null in tests: nobody authorized anything
    private ProjectAccess projects;      // null in tests: no projects
    private com.superagent.platform.settings.SettingsService system; // null in tests: no local directories

    @Autowired(required = false)
    void setSystem(com.superagent.platform.settings.SettingsService system) {
        this.system = system;
    }

    @Override
    public List<java.nio.file.Path> localRoots() {
        return system == null ? List.of() : system.codeRoots().stream().map(java.nio.file.Path::of).toList();
    }

    public TaskPlatformServices(PluginSettings settings, TaskStore tasks) {
        this.settings = settings;
        this.tasks = tasks;
    }

    @Autowired(required = false)
    void setConnectors(ConnectorService connectors) {
        this.connectors = connectors;
    }

    @Autowired(required = false)
    void setProjects(ProjectAccess projects) {
        this.projects = projects;
    }

    @Override
    public String setting(String kind, String key) {
        return settings.value(kind, key);
    }

    @Override
    public Optional<String> connectorToken(String connectorId, String owner) {
        return connectors == null ? Optional.empty() : connectors.userToken(connectorId, owner);
    }

    @Override
    public Optional<String> connectorSite(String connectorId, String owner) {
        return connectors == null ? Optional.empty() : connectors.authorizedSite(connectorId, owner);
    }

    @Override
    public List<ProjectRepo> projectRepos(String agentId) {
        return projects == null ? List.of() : projects.reposOfAgent(agentId);
    }

    @Override
    public List<Task> tasksOf(String owner, String kind) {
        return tasks.listTasks().stream()
                .filter(t -> Objects.equals(owner, t.createdBy()) && kind.equals(t.flow()) && t.status() != TaskStatus.DELETED)
                .sorted(Comparator.comparing(Task::createdAt).reversed()).toList();
    }
}
