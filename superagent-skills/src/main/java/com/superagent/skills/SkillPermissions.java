package com.superagent.skills;

import com.superagent.core.permission.PermissionRequest;
import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;
import com.superagent.core.skill.Skill;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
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
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Skills (and the work types kept as skills) as permission resources (docs/superagent-permission.html §5.5): type
 * {@code skill}, actions {@code view} (see it, read it, attach it to an agent, use it in a run) and {@code manage}
 * (change, delete, add or remove images). The relation comes from the skill's own data: a personal skill belongs to
 * its owner alone; a company skill is readable by every member and managed by administrators. The resource id
 * {@code company} stands for the company-level layer itself (creating or moving a skill into it). The default is
 * what skills always allowed and is the ceiling: rules or the company's permission system can only narrow it.
 */
@Configuration(proxyBeanMethods = false)
public class SkillPermissions {

    public static final String TYPE = "skill";
    public static final String VIEW = "view";
    public static final String MANAGE = "manage";

    /** The resource id standing for the company-wide skill layer. */
    public static final String LAYER = "company";

    static final String OWNER = "owner";
    static final String ADMIN = "admin";
    static final String MEMBER = "member";

    private final SkillStore store;
    private final UserStore users;
    private Supplier<PermissionService> permissions = () -> null;
    private Supplier<SubjectResolver> subjects = () -> null;

    public SkillPermissions(SkillStore store, UserStore users) {
        this.store = store;
        this.users = users;
    }

    @Autowired
    void wire(ObjectProvider<PermissionService> permissions, ObjectProvider<SubjectResolver> subjects) {
        this.permissions = permissions::getIfAvailable;
        this.subjects = subjects::getIfAvailable;
    }

    /** Without Spring (tests). */
    public void useEngine(PermissionService permissions, SubjectResolver subjects) {
        this.permissions = () -> permissions;
        this.subjects = () -> subjects;
    }

    @Bean
    ResourceType skillResourceType() {
        return new ResourceType(TYPE, Set.of(VIEW, MANAGE), Set.of(OWNER, ADMIN, MEMBER),
                new SkillRelations(), SkillPermissions::defaultPolicy, null);
    }

    private final class SkillRelations implements RelationResolver {

        @Override
        public String resolve(Subject subject, ResourceRef resource) {
            return subject == null || resource.id() == null ? null
                    : LAYER.equals(resource.id()) ? layerRelation(subject)
                            : store.find(resource.id()).filter(s -> !s.deleted())
                                    .map(s -> relation(subject, s)).orElse(null);
        }

        @Override
        public Map<String, String> resolveAll(Subject subject, Collection<ResourceRef> resources) {
            Map<String, String> out = new HashMap<>();
            out.put(LAYER, layerRelation(subject));
            for (Skill s : store.list()) {
                String relation = relation(subject, s);
                if (relation != null) {
                    out.put(s.id(), relation);
                }
            }
            return out;
        }
    }

    private static String layerRelation(Subject subject) {
        return isAdmin(subject) ? ADMIN : MEMBER;
    }

    /** The subject's relation to the live skill, or null (personal skills of others stay out of reach). */
    String relation(Subject subject, Skill s) {
        if (subject == null || subject.userId() == null || s == null || s.deleted()) {
            return null;
        }
        String owner = SkillService.ownerOf(s);
        return owner == null ? layerRelation(subject) : owner.equals(subject.userId()) ? OWNER : null;
    }

    /** For a person, without the engine: their relation to the skill (personal: owner only; company: member or admin). */
    public String relation(String user, Skill s) {
        if (user == null || s == null || s.deleted()) {
            return null;
        }
        String owner = SkillService.ownerOf(s);
        return owner == null ? (isAdmin(user) ? ADMIN : MEMBER) : owner.equals(user) ? OWNER : null;
    }

    private static boolean isAdmin(Subject subject) {
        return subject.roles().contains("ADMIN");
    }

    private boolean isAdmin(String user) {
        return users.findById(user).map(User::isAdmin).orElse(false);
    }

    /** Whether {@code user} may {@code action} the skill; the default is the ceiling. */
    public boolean permits(String user, Skill s, String action) {
        if (user == null || s == null) {
            return false;
        }
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (engine == null || resolver == null) {
            if (com.superagent.permission.PermissionRequired.required()) {
                return false;
            }
            String relation = relation(user, s);
            return relation != null && defaultPolicy(null, action, null, relation, Map.of()) == DefaultPolicy.Outcome.ALLOW;
        }
        Subject subject;
        try {
            subject = resolver.resolve(user);
        } catch (RuntimeException e) {
            return false; // without the person's roles and groups, a rule denying them couldn't apply
        }
        return decide(engine, subject, action, s.id());
    }

    /** Ids of those of {@code skills} that {@link #permits} says yes to, for a whole list in a few queries. */
    public Set<String> permitted(String user, Collection<Skill> skills, String action) {
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (user == null || skills.isEmpty()) {
            return Set.of();
        }
        if (engine == null || resolver == null) {
            return skills.stream().filter(s -> permits(user, s, action)).map(Skill::id).collect(Collectors.toSet());
        }
        Subject subject;
        try {
            subject = resolver.resolve(user);
        } catch (RuntimeException e) {
            return Set.of(); // as in permits
        }
        return engine.allowed(subject, action, TYPE, skills.stream().filter(s -> {
            String relation = relation(subject, s);
            return relation != null && defaultPolicy(subject, action, null, relation, Map.of()) == DefaultPolicy.Outcome.ALLOW;
        }).map(Skill::id).toList());
    }

    /** Whether {@code user} may {@code action} the company-wide layer: create a company skill or move one into it. */
    public boolean permitsLayer(String user, String action) {
        if (user == null) {
            return false;
        }
        PermissionService engine = permissions.get();
        SubjectResolver resolver = subjects.get();
        if (engine == null || resolver == null) {
            if (com.superagent.permission.PermissionRequired.required()) {
                return false;
            }
            String relation = isAdmin(user) ? ADMIN : MEMBER;
            return defaultPolicy(null, action, null, relation, Map.of()) == DefaultPolicy.Outcome.ALLOW;
        }
        Subject subject;
        try {
            subject = resolver.resolve(user);
        } catch (RuntimeException e) {
            return false;
        }
        return decide(engine, subject, action, LAYER);
    }

    private boolean decide(PermissionService engine, Subject subject, String action, String resourceId) {
        String relation = LAYER.equals(resourceId) ? layerRelation(subject)
                : store.find(resourceId).filter(s -> !s.deleted()).map(s -> relation(subject, s)).orElse(null);
        ResourceRef resource = new ResourceRef(TYPE, resourceId);
        if (relation == null || defaultPolicy(subject, action, resource, relation, Map.of()) != DefaultPolicy.Outcome.ALLOW) {
            return false;
        }
        return engine.check(new PermissionRequest(subject, action, resource)).allowed();
    }

    /** What skills always allowed: a personal skill's owner everything; company skills read by members and managed by admins. */
    static DefaultPolicy.Outcome defaultPolicy(Subject subject, String action, ResourceRef resource, String relation,
                                               Map<String, Object> context) {
        if (OWNER.equals(relation) || ADMIN.equals(relation)) {
            return DefaultPolicy.Outcome.ALLOW;
        }
        return MEMBER.equals(relation) && VIEW.equals(action) ? DefaultPolicy.Outcome.ALLOW : DefaultPolicy.Outcome.DENY;
    }
}
