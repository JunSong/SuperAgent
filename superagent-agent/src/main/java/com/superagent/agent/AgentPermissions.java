package com.superagent.agent;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.permission.PermissionRequest;
import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;
import com.superagent.core.project.ProjectAccess;
import com.superagent.permission.DefaultPolicy;
import com.superagent.permission.PermissionService;
import com.superagent.permission.ResourceType;
import com.superagent.permission.SubjectResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Agents as permission resources (docs/superagent-permission.html §5.5): type {@code agent}, actions {@code use}
 * (open it, read its conversation and memory, talk to it) and {@code manage} (what its owner does: edit, delete,
 * edit memory, share). The relation comes from the agent's own data: owner, collaborator, or through a project.
 * The default is what agents always allowed and is also the ceiling: rules or the company's permission system may
 * only narrow it, so an agent nobody shared with you stays out of reach whatever a rule says.
 */
@Configuration(proxyBeanMethods = false)
public class AgentPermissions {

    public static final String TYPE = "agent";
    public static final String USE = "use";
    public static final String MANAGE = "manage";

    static final String OWNER = "owner";
    static final String COLLABORATOR = "collaborator";
    static final String PROJECT = "project";

    private final AgentStore store;
    private final AgentMemberStore members;
    // Lazy: projects and the engine themselves (indirectly) read the resource types declared here.
    private Supplier<ProjectAccess> projects = () -> null;
    private Supplier<PermissionService> permissions = () -> null;
    private Supplier<SubjectResolver> subjects = () -> null;

    public AgentPermissions(AgentStore store, AgentMemberStore members) {
        this.store = store;
        this.members = members;
    }

    @Autowired
    void wire(ObjectProvider<ProjectAccess> projects, ObjectProvider<PermissionService> permissions,
              ObjectProvider<SubjectResolver> subjects) {
        this.projects = projects::getIfAvailable;
        this.permissions = permissions::getIfAvailable;
        this.subjects = subjects::getIfAvailable;
    }

    /** Without Spring (tests, and the services' own fallback before wiring). */
    public void useProjects(ProjectAccess projects) {
        this.projects = () -> projects;
    }

    void useEngine(PermissionService permissions, SubjectResolver subjects) {
        this.permissions = () -> permissions;
        this.subjects = () -> subjects;
    }

    @Bean
    ResourceType agentResourceType() {
        return new ResourceType(TYPE, Set.of(USE, MANAGE), Set.of(OWNER, COLLABORATOR, PROJECT),
                (subject, resource) -> subject == null ? null : relation(subject.userId(), resource.id()),
                AgentPermissions::defaultPolicy, null);
    }

    /** The user's closest relation to the live agent, or null (no such agent, deleted, or not theirs to open). */
    public String relation(String user, String agentId) {
        Agent agent = agentId == null ? null : live(agentId);
        return agent == null ? null : relation(user, agent);
    }

    private Agent live(String agentId) {
        return store.find(agentId).filter(a -> a.status() != AgentStatus.DELETED).orElse(null);
    }

    private String relation(String user, Agent agent) {
        if (user == null) {
            return null;
        }
        if (Objects.equals(agent.owner(), user)) {
            return OWNER;
        }
        if (members.members(agent.id()).stream().anyMatch(m -> user.equals(m.username()))) {
            return COLLABORATOR;
        }
        ProjectAccess p = projects.get();
        return p != null && p.sharesProject(agent.id(), user) ? PROJECT : null;
    }

    /**
     * Whether {@code user} may {@code action} the agent. What the relation allows by default is the ceiling; the
     * company's permissions (built-in rules or its own system) can only take away from it. A person's SuperAgent is
     * theirs alone and isn't subject to rules: it is how they use the platform at all.
     */
    public boolean permits(String user, Agent agent, String action) {
        String relation = agent == null || agent.status() == AgentStatus.DELETED ? null : relation(user, agent);
        if (relation == null || defaultPolicy(null, action, null, relation, Map.of()) != DefaultPolicy.Outcome.ALLOW) {
            return false;
        }
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (agent.isSuper()) {
            return true; // a person's SuperAgent isn't subject to rules
        }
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
        return engine.check(new PermissionRequest(subject, action, new ResourceRef(TYPE, agent.id()))).allowed();
    }

    public boolean permits(String user, String agentId, String action) {
        return agentId != null && permits(user, live(agentId), action);
    }

    /** Ids of those of {@code agents} that {@link #permits} says yes to, for a whole list in a few queries. */
    public Set<String> permitted(String user, Collection<Agent> agents, String action) {
        if (user == null || agents.isEmpty()) {
            return Set.of();
        }
        Set<String> shared = new HashSet<>(members.agentsOf(user));
        ProjectAccess p = projects.get();
        if (p != null) {
            shared.addAll(p.agentsThroughProjects(user));
        }
        // Only the few agents that could be theirs are judged one by one; everybody else's are out already.
        return agents.stream().filter(a -> user.equals(a.owner()) || shared.contains(a.id()))
                .filter(a -> permits(user, a, action)).map(Agent::id).collect(Collectors.toSet());
    }

    /** What agents always allowed: the owner everything; collaborators and project members use it. */
    static DefaultPolicy.Outcome defaultPolicy(Subject subject, String action, ResourceRef resource, String relation,
                                               Map<String, Object> context) {
        if (OWNER.equals(relation)) {
            return DefaultPolicy.Outcome.ALLOW;
        }
        if ((COLLABORATOR.equals(relation) || PROJECT.equals(relation)) && USE.equals(action)) {
            return DefaultPolicy.Outcome.ALLOW;
        }
        return DefaultPolicy.Outcome.DENY;
    }
}
