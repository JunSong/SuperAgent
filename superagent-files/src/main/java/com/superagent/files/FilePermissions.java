package com.superagent.files;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.permission.PermissionRequest;
import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.permission.DefaultPolicy;
import com.superagent.permission.PermissionService;
import com.superagent.permission.RelationResolver;
import com.superagent.permission.ResourceType;
import com.superagent.permission.SubjectResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Work files as permission resources (docs/superagent-permission.html §5.5): type {@code file}, actions {@code read}
 * (see, download, quote it) and {@code manage} (rename, delete, retag, re-index). The relation comes from the file's
 * own data: the person who gave the instruction ({@code owner}), the owner of its Agent ({@code agent_owner}), the
 * Agent's collaborators and project members ({@code agent_user}), or a project it was put in ({@code project}).
 * The default is what files always allowed and is the ceiling: rules or the company's permission system only narrow.
 */
@Configuration(proxyBeanMethods = false)
public class FilePermissions {

    public static final String TYPE = "file";
    public static final String READ = "read";
    public static final String MANAGE = "manage";

    static final String OWNER = "owner";
    static final String AGENT_OWNER = "agent_owner";
    static final String AGENT_USER = "agent_user";
    static final String PROJECT = "project";

    private final WorkFileStore files;
    private final AgentStore agents;
    private final AgentMemberStore members;
    // Lazy: projects and the engine reach back to services that themselves read files.
    private Supplier<ProjectAccess> projects = () -> null;
    private Supplier<PermissionService> permissions = () -> null;
    private Supplier<SubjectResolver> subjects = () -> null;

    public FilePermissions(WorkFileStore files, AgentStore agents, AgentMemberStore members) {
        this.files = files;
        this.agents = agents;
        this.members = members;
    }

    @Autowired
    void wire(ObjectProvider<ProjectAccess> projects, ObjectProvider<PermissionService> permissions,
              ObjectProvider<SubjectResolver> subjects) {
        this.projects = projects::getIfAvailable;
        this.permissions = permissions::getIfAvailable;
        this.subjects = subjects::getIfAvailable;
    }

    /** Without Spring (tests, and the service's own fallback before wiring). */
    public void useProjects(ProjectAccess projects) {
        this.projects = () -> projects;
    }

    void useEngine(PermissionService permissions, SubjectResolver subjects) {
        this.permissions = () -> permissions;
        this.subjects = () -> subjects;
    }

    @Bean
    ResourceType fileResourceType() {
        return new ResourceType(TYPE, Set.of(READ, MANAGE), Set.of(OWNER, AGENT_OWNER, AGENT_USER, PROJECT),
                new FileRelations(), FilePermissions::defaultPolicy, null);
    }

    private final class FileRelations implements RelationResolver {

        @Override
        public String resolve(Subject subject, ResourceRef resource) {
            return subject == null || resource.id() == null ? null
                    : files.find(resource.id()).filter(f -> !f.deleted())
                            .map(f -> relation(subject.userId(), f)).orElse(null);
        }

        @Override
        public Map<String, String> resolveAll(Subject subject, Collection<ResourceRef> resources) {
            Reach reach = reach(subject.userId());
            Map<String, String> out = new HashMap<>();
            for (WorkFile f : files.findAll(resources.stream().map(ResourceRef::id).toList())) {
                String relation = f.deleted() ? null : reach.relation(f);
                if (relation != null) {
                    out.put(f.id(), relation);
                }
            }
            return out;
        }
    }

    /** The user's closest relation to the file, or null. Callers that only want live files filter deleted ones out. */
    String relation(String user, WorkFile f) {
        if (user == null || f == null) {
            return null;
        }
        if (user.equals(f.owner())) {
            return OWNER;
        }
        Agent agent = f.agentId() == null ? null
                : agents.find(f.agentId()).filter(a -> a.status() != AgentStatus.DELETED).orElse(null);
        if (agent != null && user.equals(agent.owner())) {
            return AGENT_OWNER;
        }
        ProjectAccess p = projects.get();
        if (agent != null && (members.members(agent.id()).stream().anyMatch(m -> user.equals(m.username()))
                || (p != null && p.sharesProject(agent.id(), user)))) {
            return AGENT_USER;
        }
        return p != null && p.visibleThroughProject(ProjectItemKind.FILE, f.id(), user) ? PROJECT : null;
    }

    /** {@link #relation} for many files of one person: what can relate them to a file, looked up once. */
    private record Reach(String user, Set<String> ownAgents, Set<String> usedAgents, Set<String> projectFiles) {

        String relation(WorkFile f) {
            if (user == null) {
                return null;
            }
            if (user.equals(f.owner())) {
                return OWNER;
            }
            if (f.agentId() != null && ownAgents.contains(f.agentId())) {
                return AGENT_OWNER;
            }
            if (f.agentId() != null && usedAgents.contains(f.agentId())) {
                return AGENT_USER;
            }
            return projectFiles.contains(f.id()) ? PROJECT : null;
        }
    }

    private Reach reach(String user) {
        if (user == null) {
            return new Reach(null, Set.of(), Set.of(), Set.of());
        }
        ProjectAccess p = projects.get();
        Set<String> shared = new HashSet<>(members.agentsOf(user));
        if (p != null) {
            shared.addAll(p.agentsThroughProjects(user));
        }
        Set<String> own = new HashSet<>();
        Set<String> used = new HashSet<>();
        for (Agent a : agents.list()) {
            if (a.status() == AgentStatus.DELETED) {
                continue;
            }
            if (user.equals(a.owner())) {
                own.add(a.id());
            } else if (shared.contains(a.id())) {
                used.add(a.id());
            }
        }
        return new Reach(user, own, used, p == null ? Set.of() : p.filesThroughProjects(user));
    }

    /** Ids of the live files a person may read, and of those in the trash they still see. */
    public record Visible(Set<String> readable, Set<String> trashed) {
    }

    /** Every file {@code user} sees: as {@link #permits} and {@link #relation} say one by one, in a few queries. */
    public Visible visible(String user) {
        Reach reach = reach(user);
        Set<String> theirAgents = new HashSet<>(reach.ownAgents());
        theirAgents.addAll(reach.usedAgents());
        return user == null ? new Visible(Set.of(), Set.of())
                : visible(reach, files.reachable(user, theirAgents, reach.projectFiles()));
    }

    /** As {@link #visible(String)}, among these files only. */
    public Visible visible(String user, Collection<WorkFile> among) {
        return among.isEmpty() ? new Visible(Set.of(), Set.of()) : visible(reach(user), among);
    }

    private Visible visible(Reach reach, Collection<WorkFile> among) {
        Set<String> live = new HashSet<>();
        Set<String> trashed = new HashSet<>();
        for (WorkFile f : among) {
            String relation = reach.relation(f);
            if (relation == null) {
                continue;
            }
            if (f.deleted()) {
                trashed.add(f.id());
            } else if (defaultPolicy(null, READ, null, relation, Map.of()) == DefaultPolicy.Outcome.ALLOW) {
                live.add(f.id());
            }
        }
        return new Visible(live.isEmpty() ? live : narrowed(reach.user(), live), trashed);
    }

    /** What the company's permissions leave of the files the relation allows reading. */
    private Set<String> narrowed(String user, Set<String> ids) {
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (engine == null || resolver == null) {
            return com.superagent.permission.PermissionRequired.required() ? Set.of() : ids;
        }
        Subject subject;
        try {
            subject = resolver.resolve(user);
        } catch (RuntimeException e) {
            return Set.of(); // as in permits
        }
        return engine.allowed(subject, READ, TYPE, ids);
    }

    /**
     * Whether {@code user} may {@code action} the file. What the relation allows by default is the ceiling; the
     * company's permissions can only take away from it.
     */
    public boolean permits(String user, WorkFile f, String action) {
        String relation = relation(user, f);
        if (relation == null || defaultPolicy(null, action, null, relation, Map.of()) != DefaultPolicy.Outcome.ALLOW) {
            return false;
        }
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (engine == null || resolver == null) {
            // Missing engine: denied unless the install explicitly says it has no permission module.
            return !com.superagent.permission.PermissionRequired.required();
        }
        Subject subject;
        try {
            subject = resolver.resolve(user);
        } catch (RuntimeException e) {
            return false; // without the person's departments and groups, a rule denying them couldn't apply
        }
        return engine.check(new PermissionRequest(subject, action, new ResourceRef(TYPE, f.id()))).allowed();
    }

    /** What files always allowed: the instruction's giver and the Agent's owner everything; the others read. */
    static DefaultPolicy.Outcome defaultPolicy(Subject subject, String action, ResourceRef resource, String relation,
                                               Map<String, Object> context) {
        if (OWNER.equals(relation) || AGENT_OWNER.equals(relation)) {
            return DefaultPolicy.Outcome.ALLOW;
        }
        if ((AGENT_USER.equals(relation) || PROJECT.equals(relation)) && READ.equals(action)) {
            return DefaultPolicy.Outcome.ALLOW;
        }
        return DefaultPolicy.Outcome.DENY;
    }
}
