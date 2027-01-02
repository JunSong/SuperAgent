package com.superagent.project;

import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectDepartmentStore;
import com.superagent.core.project.ProjectMember;
import com.superagent.core.project.ProjectStore;
import com.superagent.permission.DefaultPolicy;
import com.superagent.permission.RelationResolver;
import com.superagent.permission.ResourceType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Projects as permission resources (docs/superagent-permission.html §5.5): type {@code project}, actions
 * {@code view} (see it), {@code use} (work in it as a member) and {@code manage} (what its owner does). The subject's
 * relation comes from the project's own data: owner, reviewer, member, or reader through one of its departments.
 * The default is what projects always allowed; a rule or the company's permission system may narrow any action and
 * widen only {@code view} (using and managing still need the membership / ownership itself).
 */
@Configuration(proxyBeanMethods = false)
public class ProjectPermissions {

    public static final String TYPE = "project";
    public static final String VIEW = "view";
    public static final String USE = "use";
    public static final String MANAGE = "manage";

    static final String OWNER = "owner";
    static final String REVIEWER = "reviewer";
    static final String MEMBER = "member";
    static final String DEPARTMENT = "department";

    private final ProjectStore store;
    private ProjectDepartmentStore visibility; // null: no department visibility

    public ProjectPermissions(ProjectStore store) {
        this.store = store;
    }

    @Autowired(required = false)
    void setVisibility(ProjectDepartmentStore visibility) {
        this.visibility = visibility;
    }

    @Bean
    ResourceType projectResourceType() {
        return new ResourceType(TYPE, Set.of(VIEW, USE, MANAGE), Set.of(OWNER, REVIEWER, MEMBER, DEPARTMENT),
                new ProjectRelations(), ProjectPermissions::defaultPolicy, null);
    }

    private final class ProjectRelations implements RelationResolver {

        @Override
        public String resolve(Subject subject, ResourceRef resource) {
            return relation(subject, resource.id());
        }

        /** Rules out the projects the subject has nothing to do with first; those left are resolved as ever. */
        @Override
        public Map<String, String> resolveAll(Subject subject, Collection<ResourceRef> resources) {
            Set<String> related = new HashSet<>(store.projectsOf(subject.userId()));
            store.list().stream().filter(p -> Objects.equals(p.owner(), subject.userId())).forEach(p -> related.add(p.id()));
            if (visibility != null && !subject.departments().isEmpty()) {
                visibility.all().forEach((id, departments) -> {
                    if (departments.stream().anyMatch(subject.departments()::contains)) {
                        related.add(id);
                    }
                });
            }
            return RelationResolver.super.resolveAll(subject,
                    resources.stream().filter(r -> related.contains(r.id())).toList());
        }
    }

    /** The subject's closest relation to the project, or null. */
    String relation(Subject subject, String projectId) {
        if (subject == null || subject.userId() == null || projectId == null) {
            return null;
        }
        Project p = store.find(projectId).orElse(null);
        if (p == null) {
            return null;
        }
        if (Objects.equals(p.owner(), subject.userId())) {
            return OWNER;
        }
        for (ProjectMember m : store.members(projectId)) {
            if (m.active() && subject.userId().equals(m.username())) {
                return m.reviewer() ? REVIEWER : MEMBER;
            }
        }
        if (visibility != null && !subject.departments().isEmpty()
                && visibility.list(projectId).stream().anyMatch(subject.departments()::contains)) {
            return DEPARTMENT;
        }
        return null;
    }

    /** What projects always allowed: the owner everything, members view and use, its departments view only. */
    static DefaultPolicy.Outcome defaultPolicy(Subject subject, String action, ResourceRef resource, String relation,
                                               Map<String, Object> context) {
        if (relation == null) {
            return DefaultPolicy.Outcome.DENY;
        }
        return switch (relation) {
            case OWNER -> DefaultPolicy.Outcome.ALLOW;
            case REVIEWER, MEMBER -> MANAGE.equals(action) ? DefaultPolicy.Outcome.DENY : DefaultPolicy.Outcome.ALLOW;
            case DEPARTMENT -> VIEW.equals(action) ? DefaultPolicy.Outcome.ALLOW : DefaultPolicy.Outcome.DENY;
            default -> DefaultPolicy.Outcome.DENY;
        };
    }
}
