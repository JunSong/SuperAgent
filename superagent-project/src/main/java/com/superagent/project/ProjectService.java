package com.superagent.project;

import com.superagent.api.project.ProjectBriefDto;
import com.superagent.api.project.ProjectDto;
import com.superagent.api.project.ProjectMemoryDto;
import com.superagent.api.project.ProjectRepoDto;
import com.superagent.api.project.ProjectRequests;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.file.ProjectFolder;
import com.superagent.core.file.ProjectFolderStore;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectBrief;
import com.superagent.core.project.ProjectContextStore;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.project.ProjectLeads;
import com.superagent.core.project.ProjectMember;
import com.superagent.core.project.ProjectMemberRole;
import com.superagent.core.memory.MemoryEvent;
import com.superagent.core.memory.MemoryEventStore;
import com.superagent.core.memory.MemoryFact;
import com.superagent.core.memory.MemoryFactStore;
import com.superagent.core.memory.MemoryScope;
import com.superagent.core.knowledge.KnowledgeIndex;
import com.superagent.core.knowledge.KnowledgeSearchQuery;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.project.ProjectStatus;
import com.superagent.core.project.ProjectStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Projects: anyone can start one and becomes its owner; the owner names it, adds and removes people, and archives it.
 * Members can use every agent in it and see every task and file made in it. An agent is in at most one project,
 * put there by its owner. Archiving keeps everything; the agents just stop taking work until the project reopens.
 *
 * <p>A project also carries what its agents share: the code repositories it works on, a brief (owner-edited) and a
 * memory (members and agents add to it). Archived, all of it is read-only.
 */
@Service
public class ProjectService implements ProjectAccess {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);
    static final int NAME_MAX = 80;
    static final int TEXT_MAX = 4000;
    /** A project memory entry is one fact: a short title (its category) and one line of text. */
    static final int MEMORY_TITLE_MAX = MemoryFact.MAX_CATEGORY;
    static final int MEMORY_MAX = MemoryFact.MAX_TEXT;

    private final ProjectStore store;
    private final ProjectItemStore items;
    private final ProjectContextStore context;
    private final MemoryFactStore factStore;
    private final MemoryEventStore eventStore;
    private final ProjectFolderStore folders;
    private final WorkFileStore files;
    private final AgentStore agents;
    private final UserStore users;
    private com.superagent.core.project.ProjectRepoPathStore repoPaths; // null in tests: members keep no paths

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRepoPaths(com.superagent.core.project.ProjectRepoPathStore repoPaths) {
        this.repoPaths = repoPaths;
    }

    // Department visibility: a project with departments can be read by the people in them.
    private com.superagent.core.memory.MemorySourceAccess sourceAccess = com.superagent.core.memory.MemorySourceAccess.OPEN;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSourceAccess(com.superagent.core.memory.MemorySourceAccess sourceAccess) {
        this.sourceAccess = sourceAccess;
    }

    private KnowledgeIndex knowledgeIndex; // null without the knowledge module: project facts then aren't searchable

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKnowledgeIndex(KnowledgeIndex knowledgeIndex) {
        this.knowledgeIndex = knowledgeIndex;
    }

    // Overview, cost and budget: absent in tests and where the stores aren't wired.
    private com.superagent.core.task.TaskStore taskStore;
    private com.superagent.core.requirement.RequirementStore requirementStore;
    private com.superagent.core.usage.UsageStore usageStore;
    private com.superagent.core.settings.SystemSettingStore settings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTaskStore(com.superagent.core.task.TaskStore taskStore) {
        this.taskStore = taskStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRequirementStore(com.superagent.core.requirement.RequirementStore requirementStore) {
        this.requirementStore = requirementStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageStore(com.superagent.core.usage.UsageStore usageStore) {
        this.usageStore = usageStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSettings(com.superagent.core.settings.SystemSettingStore settings) {
        this.settings = settings;
    }

    private com.superagent.core.project.ProjectDepartmentStore visibility;
    private com.superagent.core.org.OrgStore org; // null in tests: no department lookup

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setVisibility(com.superagent.core.project.ProjectDepartmentStore visibility) {
        this.visibility = visibility;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOrg(com.superagent.core.org.OrgStore org) {
        this.org = org;
    }

    // The company's permissions (docs/superagent-permission.html): null in tests and where the engine isn't wired,
    // and then the project's own membership rules decide alone, as they always did.
    private com.superagent.permission.PermissionService permissions;
    private com.superagent.permission.SubjectResolver subjects;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPermissions(com.superagent.permission.PermissionService permissions,
                        com.superagent.permission.SubjectResolver subjects) {
        this.permissions = permissions;
        this.subjects = subjects;
    }

    /**
     * Whether the company's permissions allow {@code user} to {@code action} the project. Without the engine: always
     * (the membership checks around it decide). A person the resolver can't resolve is denied.
     */
    private boolean permitted(String projectId, String user, String action) {
        if (permissions == null || subjects == null) {
            return !com.superagent.permission.PermissionRequired.required();
        }
        com.superagent.core.permission.Subject subject;
        try {
            subject = subjects.resolve(user);
        } catch (RuntimeException e) {
            return false; // without the person's departments and groups, a rule denying them couldn't apply
        }
        return permissions.check(new com.superagent.core.permission.PermissionRequest(subject, action,
                new com.superagent.core.permission.ResourceRef(ProjectPermissions.TYPE, projectId))).allowed();
    }

    /** With the engine wired, a view can also come from a rule (or the company's permission system). */
    private boolean viewable(String projectId, String user) {
        if (permissions == null || subjects == null) {
            if (com.superagent.permission.PermissionRequired.required()) {
                return false;
            }
            return store.projectsOf(user).contains(projectId) || inItsDepartments(projectId, visibleDepartments(user));
        }
        return permitted(projectId, user, ProjectPermissions.VIEW);
    }

    // Lazy: the lead's maker (the agent module) itself reads projects.
    private com.superagent.core.sandbox.SandboxOwners sandboxes; // null in tests: no persistent sandboxes
    private org.springframework.beans.factory.ObjectProvider<ProjectLeads> leads; // null in tests: no lead agent

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSandboxes(com.superagent.core.sandbox.SandboxOwners sandboxes) {
        this.sandboxes = sandboxes;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLeads(org.springframework.beans.factory.ObjectProvider<ProjectLeads> leads) {
        this.leads = leads;
    }

    public ProjectService(ProjectStore store, ProjectItemStore items, ProjectContextStore context, ProjectFolderStore folders,
                          WorkFileStore files, AgentStore agents, UserStore users, MemoryFactStore factStore,
                          MemoryEventStore eventStore) {
        this.store = store;
        this.items = items;
        this.context = context;
        this.factStore = factStore;
        this.eventStore = eventStore;
        this.folders = folders;
        this.files = files;
        this.agents = agents;
        this.users = users;
    }

    // --- projects ---

    public ProjectDto create(String owner, String name, String description) {
        Instant now = Instant.now();
        Project p = new Project(UUID.randomUUID().toString(), name(name), blank(description), owner, ProjectStatus.ACTIVE,
                now, now, null);
        store.save(p);
        store.saveMember(new ProjectMember(p.id(), owner, owner, true, now, now));
        if (sandboxes != null) {
            sandboxes.assignProject(p.id()); // the project's persistent sandbox is assigned when it is created
        }
        ProjectLeads maker = leads == null ? null : leads.getIfAvailable();
        if (maker != null) {
            items.assign(ProjectItemKind.AGENT, maker.createLead(owner, p.name()), p.id());
        }
        log.info("project {} created by {}", p.id(), owner);
        return toDto(p, owner);
    }

    /** The user's projects: active ones first, then archived, most recently changed first. */
    public List<ProjectDto> list(String user) {
        if (permissions != null && subjects != null && user != null) {
            return store.list().stream().filter(p -> viewable(p.id(), user))
                    .sorted(Comparator.comparing(Project::archived)
                            .thenComparing(Project::updatedAt, Comparator.reverseOrder()))
                    .map(p -> toDto(p, user)).toList();
        }
        Set<String> mine = ownAndDepartmentProjects(user);
        return store.list().stream().filter(p -> mine.contains(p.id()))
                .sorted(Comparator.comparing(Project::archived).thenComparing(Project::updatedAt, Comparator.reverseOrder()))
                .map(p -> toDto(p, user)).toList();
    }

    public ProjectDto get(String id, String user) {
        return toDto(requireVisible(id, user), user);
    }

    public ProjectDto update(String id, String user, String name, String description) {
        Project p = requireOwner(id, user).withDetails(name(name), blank(description));
        store.save(p);
        return toDto(p, user);
    }

    public ProjectDto archive(String id, String user) {
        return setStatus(id, user, ProjectStatus.ARCHIVED);
    }

    public ProjectDto reopen(String id, String user) {
        return setStatus(id, user, ProjectStatus.ACTIVE);
    }

    private ProjectDto setStatus(String id, String user, ProjectStatus status) {
        Project p = requireOwner(id, user);
        if (p.status() != status) {
            p = p.withStatus(status);
            store.save(p);
            log.info("project {} {} by {}", id, status == ProjectStatus.ARCHIVED ? "archived" : "reopened", user);
            if (status == ProjectStatus.ARCHIVED && sandboxes != null) {
                sandboxes.removeProject(id);
            }
        }
        return toDto(p, user);
    }

    // --- members ---

    public ProjectDto addMembers(String id, String owner, List<String> usernames) {
        Project p = requireOwner(id, owner);
        Set<String> current = new LinkedHashSet<>(memberNames(id));
        Instant now = Instant.now();
        for (String who : usernames == null ? List.<String>of() : usernames) {
            String key = who == null ? "" : who.strip();
            // Named by user id (the picker) or username; kept as the id.
            User u = users.findById(key).or(() -> users.findByUsername(key))
                    .orElseThrow(() -> new IllegalArgumentException("没有这个用户：" + who));
            if (current.add(u.id())) {
                store.saveMember(new ProjectMember(id, u.id(), owner, true, now, now));
            }
        }
        return toDto(p, owner);
    }

    public ProjectDto setMemberRole(String id, String owner, String username, ProjectMemberRole role) {
        Project p = requireOwner(id, owner);
        if (role == null) {
            throw new IllegalArgumentException("角色要填");
        }
        if (Objects.equals(p.owner(), username)) {
            throw new IllegalArgumentException("负责人不需要设角色");
        }
        ProjectMember m = store.members(id).stream()
                .filter(x -> x.username().equals(username) && x.active())
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("这个人不在项目里"));
        store.saveMember(new ProjectMember(id, username, m.addedBy(), true, m.createdAt(), Instant.now(), role));
        return toDto(p, owner);
    }

    public ProjectDto removeMember(String id, String owner, String username) {
        Project p = requireOwner(id, owner);
        if (Objects.equals(p.owner(), username)) {
            throw new IllegalArgumentException("负责人不能移出自己的项目");
        }
        store.members(id).stream().filter(m -> m.username().equals(username)).findFirst()
                .ifPresent(m -> store.saveMember(new ProjectMember(id, username, m.addedBy(), false, m.createdAt(), Instant.now())));
        return toDto(p, owner);
    }

    // --- repositories ---

    public List<ProjectRepoDto> repos(String id, String user) {
        requireMember(id, user);
        Map<String, String> mine = repoPaths == null ? Map.of() : repoPaths.paths(id, user);
        return context.repos(id).stream().map(r -> withPath(toDto(r), mine.get(r.id()))).toList();
    }

    /**
     * Where {@code user} keeps one of the project's repositories on their own computer (v0.4 §8): a coding task they set
     * to run there works in that checkout. Any member, for themselves; a blank path forgets it.
     */
    public List<ProjectRepoDto> setMyRepoPath(String id, String user, String repoId, ProjectRequests.RepoPath r) {
        requireWritable(requireMember(id, user));
        if (repoPaths == null) {
            throw new IllegalStateException("project repository paths are not stored here");
        }
        context.repos(id).stream().filter(x -> x.id().equals(repoId)).findFirst()
                .orElseThrow(() -> new ProjectNotFoundException(repoId));
        repoPaths.set(id, repoId, user, checkedPath(r == null ? null : r.path()));
        return repos(id, user);
    }

    /** An absolute path on the member's computer (Unix or Windows), or null to forget it. */
    static String checkedPath(String path) {
        String p = blank(path) == null ? null : path.strip();
        if (p == null) {
            return null;
        }
        if (p.length() > 1024 || p.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("路径太长或含有控制字符");
        }
        if (!p.startsWith("/") && !p.matches("(?i)[a-z]:[\\\\/].*")) {
            throw new IllegalArgumentException("请填你电脑上仓库的完整路径，如 /Users/you/code/app 或 C:\\code\\app");
        }
        return p;
    }

    @Override
    public Optional<String> localRepoPath(String projectId, String repoLocation, String user) {
        if (repoPaths == null || projectId == null || repoLocation == null || user == null) {
            return Optional.empty();
        }
        return context.repos(projectId).stream().filter(r -> sameRepo(r.location(), repoLocation)).findFirst()
                .map(r -> repoPaths.paths(projectId, user).get(r.id()));
    }

    /** {@code https://host/a/b.git}, {@code https://host/a/b/} and {@code https://HOST/a/b} are one repository. */
    static boolean sameRepo(String a, String b) {
        java.util.function.UnaryOperator<String> plain = x -> x.strip().replaceAll("/+$", "").replaceAll("(?i)\\.git$", "")
                .toLowerCase(java.util.Locale.ROOT);
        return plain.apply(a).equals(plain.apply(b));
    }

    private static ProjectRepoDto withPath(ProjectRepoDto d, String path) {
        return new ProjectRepoDto(d.id(), d.name(), d.location(), d.defaultBranch(), d.delivery(), d.purpose(), d.updatedBy(),
                d.updatedByName(), d.updatedAt(), d.agentId(), d.agentName(), path);
    }

    /** Adds a repository ({@code repoId} null) or changes one. Owner only. */
    public List<ProjectRepoDto> saveRepo(String id, String user, String repoId, ProjectRequests.Repo r) {
        writeRepo(requireWritable(requireOwner(id, user)), repoId, r, new Origin(user, null, null, null));
        return repos(id, user);
    }

    public List<ProjectRepoDto> deleteRepo(String id, String user, String repoId) {
        requireWritable(requireOwner(id, user));
        context.deleteRepo(id, repoId);
        return repos(id, user);
    }

    private ProjectRepo writeRepo(Project p, String repoId, ProjectRequests.Repo r, Origin origin) {
        List<ProjectRepo> current = context.repos(p.id());
        String name = required(r == null ? null : r.name(), "请填写仓库名称", NAME_MAX);
        String location = required(r.location(), "请填写仓库地址（本地路径或 git 地址）", 1024);
        String delivery = blank(r.delivery()) == null ? ProjectRepo.MERGE : r.delivery().strip().toLowerCase();
        if (!ProjectRepo.MERGE.equals(delivery) && !ProjectRepo.PR.equals(delivery)) {
            throw new IllegalArgumentException("交付方式只能是 merge 或 pr");
        }
        Instant now = Instant.now();
        ProjectRepo existing = repoId == null ? null : repoIn(current, repoId);
        String mergeRole = mergeRole(r.mergeRole(),
                existing == null ? ProjectRepo.MERGE_OWNER_OR_REVIEWER : existing.mergeRole());
        ProjectRepo repo = new ProjectRepo(existing == null ? UUID.randomUUID().toString() : existing.id(), p.id(), name, location,
                blank(r.defaultBranch()), delivery, limit(blank(r.purpose()), TEXT_MAX, "用途说明"),
                existing == null ? current.stream().mapToInt(ProjectRepo::position).max().orElse(-1) + 1 : existing.position(),
                existing == null ? now : existing.createdAt(), now, origin.user(), origin.agentId(), origin.sessionId(),
                origin.taskId(), mergeRole);
        context.saveRepo(repo);
        return repo;
    }

    /** New repositories start with a human merge gate; changing one keeps its gate unless the request names another. */
    private static String mergeRole(String requested, String fallback) {
        if (requested == null) {
            return fallback;
        }
        String value = requested.strip();
        if (value.isEmpty()) {
            return null; // explicitly off: the old automatic delivery
        }
        String role = value.toUpperCase(java.util.Locale.ROOT);
        if (!ProjectRepo.MERGE_OWNER.equals(role) && !ProjectRepo.MERGE_REVIEWER.equals(role)
                && !ProjectRepo.MERGE_OWNER_OR_REVIEWER.equals(role)) {
            throw new IllegalArgumentException("合并门槛只能是 OWNER / REVIEWER / OWNER_OR_REVIEWER，或留空关闭");
        }
        return role;
    }

    private static ProjectRepo repoIn(List<ProjectRepo> repos, String repoId) {
        return repos.stream().filter(x -> x.id().equals(repoId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("没有这个仓库：" + repoId));
    }

    // --- brief ---

    public ProjectBriefDto brief(String id, String user) {
        requireMember(id, user);
        return context.brief(id).map(this::toDto).orElse(new ProjectBriefDto(null, null, null, null, null, null, null, null, null));
    }

    public ProjectBriefDto saveBrief(String id, String user, ProjectRequests.Brief b) {
        requireWritable(requireOwner(id, user));
        writeBrief(id, b, new Origin(user, null, null, null));
        return brief(id, user);
    }

    private ProjectBrief writeBrief(String projectId, ProjectRequests.Brief b, Origin origin) {
        ProjectBrief brief = new ProjectBrief(projectId, limit(blank(b.goal()), TEXT_MAX, "目标"),
                limit(blank(b.background()), TEXT_MAX, "背景"), limit(blank(b.norms()), TEXT_MAX, "规范"),
                limit(blank(b.glossary()), TEXT_MAX, "术语"), origin.user(), Instant.now(), origin.agentId(), origin.sessionId(),
                origin.taskId());
        context.saveBrief(brief);
        return brief;
    }

    // --- agents keeping the brief and repositories ---

    /** Who a change came from: the person, and the agent with its conversation or task when one acted for them. */
    private record Origin(String user, String agentId, String sessionId, String taskId) {
    }

    /**
     * An agent changes the brief of the project it's working in, on behalf of {@code initiator} (who set the run off),
     * who must be the project's owner. Fields left null keep their value; blank clears one.
     */
    public ProjectBrief updateBriefAsAgent(String agentId, String taskId, String sessionId, String initiator,
                                           ProjectRequests.Brief change) {
        Project p = ownedProjectOfRun(agentId, taskId, initiator);
        ProjectBrief cur = context.brief(p.id()).orElse(new ProjectBrief(p.id(), null, null, null, null, null, null));
        ProjectRequests.Brief merged = new ProjectRequests.Brief(pick(change.goal(), cur.goal()),
                pick(change.background(), cur.background()), pick(change.norms(), cur.norms()),
                pick(change.glossary(), cur.glossary()));
        return writeBrief(p.id(), merged, new Origin(initiator, agentId, sessionId, taskId));
    }

    /**
     * An agent adds ({@code repoId} null) or changes a repository of the project it's working in; fields left null on a
     * change keep their value. Owner only, as {@link #updateBriefAsAgent}.
     */
    public ProjectRepo saveRepoAsAgent(String agentId, String taskId, String sessionId, String initiator, String repoId,
                                       ProjectRequests.Repo change) {
        Project p = ownedProjectOfRun(agentId, taskId, initiator);
        ProjectRequests.Repo r = change;
        if (repoId != null) {
            ProjectRepo cur = repoIn(context.repos(p.id()), repoId);
            r = new ProjectRequests.Repo(pick(change.name(), cur.name()), pick(change.location(), cur.location()),
                    pick(change.defaultBranch(), cur.defaultBranch()), pick(change.delivery(), cur.delivery()),
                    pick(change.purpose(), cur.purpose()));
        }
        return writeRepo(p, repoId, r, new Origin(initiator, agentId, sessionId, taskId));
    }

    /** An agent removes a repository of the project it's working in; returns its name. */
    public String deleteRepoAsAgent(String agentId, String taskId, String initiator, String repoId) {
        Project p = ownedProjectOfRun(agentId, taskId, initiator);
        ProjectRepo repo = repoIn(context.repos(p.id()), repoId);
        context.deleteRepo(p.id(), repo.id());
        return repo.name();
    }

    private Project ownedProjectOfRun(String agentId, String taskId, String initiator) {
        Project p = projectOfRun(agentId, taskId).flatMap(store::find)
                .orElseThrow(() -> new IllegalArgumentException("你不在任何项目里，没有项目说明和仓库可改"));
        requireWritable(p);
        if (initiator == null || !Objects.equals(p.owner(), initiator)) {
            throw new ProjectForbiddenException("需要项目负责人来改：项目说明和仓库只有负责人（" + displayName(p.owner())
                    + "）发起的对话或任务才能修改，可以把修改建议告诉用户，或记进项目记忆");
        }
        return p;
    }

    private static String pick(String change, String current) {
        return change == null ? current : change;
    }

    // --- memory ---

    /** The project's memory: facts in the shared memory model, one line each (its title is the fact's category). */
    public List<ProjectMemoryDto> memories(String id, String user) {
        requireMember(id, user);
        return factStore.list(MemoryScope.PROJECT, id, true).stream()
                .filter(f -> sourceAccess.canRead(f.sourceRef(), user))
                .map(this::toDto).toList();
    }

    /** A member writes an entry themselves; the model never rewrites what a person wrote. */
    public ProjectMemoryDto addMemory(String id, String user, ProjectRequests.Memory m) {
        requireWritable(requireMember(id, user));
        return toDto(writeMemory(id, null, null, null, user, m.title(), m.content(), true));
    }

    public ProjectMemoryDto updateMemory(String id, String memoryId, String user, ProjectRequests.Memory m) {
        requireWritable(requireMember(id, user));
        MemoryFact e = memoryIn(id, memoryId);
        Instant now = Instant.now();
        MemoryFact next = e.withText(memoryTitle(m.title()), memoryText(m.content(), true), user, now)
                .withPinned(true, user, now);
        saveFact(next, MemoryEvent.Action.UPDATE, e.text(), user);
        return toDto(next);
    }

    public void deleteMemory(String id, String memoryId, String user) {
        requireWritable(requireMember(id, user));
        MemoryFact e = memoryIn(id, memoryId);
        saveFact(e.withStatus(MemoryFact.Status.DELETED, user, Instant.now()), MemoryEvent.Action.DELETE, e.text(), user);
    }

    /**
     * An agent writes to (or, with {@code memoryId}, revises an entry of) the memory of the project it's working in:
     * the task's project, else its own. Its source (the conversation or task) is recorded on the fact.
     */
    public MemoryFact writeMemoryAsAgent(String agentId, String taskId, String sessionId, String initiator, String memoryId,
                                          String title, String content) {
        Project p = projectOfRun(agentId, taskId).flatMap(store::find)
                .orElseThrow(() -> new IllegalArgumentException("你不在任何项目里，没有项目记忆可写"));
        requireWritable(p);
        if (memoryId != null) {
            MemoryFact e = memoryIn(p.id(), memoryId);
            Instant now = Instant.now();
            MemoryFact next = e.withText(memoryTitle(title), memoryText(content, true), initiator, now);
            saveFact(next, MemoryEvent.Action.UPDATE, e.text(), initiator);
            return next;
        }
        return writeMemory(p.id(), agentId, sessionId, taskId, initiator, title, content, false);
    }

    /** The full shared context of the project this run is in, or one memory entry in full; for the read tool. */
    public String readContext(String agentId, String taskId, String memoryId) {
        Project p = projectOfRun(agentId, taskId).flatMap(store::find)
                .orElseThrow(() -> new IllegalArgumentException("你不在任何项目里，没有项目上下文"));
        if (memoryId != null) {
            MemoryFact m = memoryIn(p.id(), memoryId);
            return "【" + m.category() + "】\n" + m.text();
        }
        return buildContext(p, Integer.MAX_VALUE);
    }

    private MemoryFact writeMemory(String projectId, String agentId, String sessionId, String taskId, String by,
                                   String title, String content, boolean pinned) {
        Instant now = Instant.now();
        MemoryFact m = new MemoryFact(UUID.randomUUID().toString(), MemoryScope.PROJECT, projectId,
                memoryTitle(title), memoryText(content, false), MemoryFact.Status.ACTIVE, sourceRef(sessionId, taskId),
                pinned ? 1.0 : 0.7, pinned, by, null, now, now, null, 0);
        saveFact(m, MemoryEvent.Action.ADD, null, by);
        return m;
    }

    private static String sourceRef(String sessionId, String taskId) {
        return taskId != null ? "task:" + taskId : sessionId != null ? "chat:" + sessionId : null;
    }

    private static String memoryTitle(String title) {
        return required(title, "请填写标题", MEMORY_TITLE_MAX);
    }

    private static String memoryText(String content, boolean required) {
        String text = blank(content);
        if (text == null) {
            if (required) {
                throw new IllegalArgumentException("请填写内容");
            }
            return "";
        }
        return limit(text, MEMORY_MAX, "内容");
    }

    private MemoryFact memoryIn(String projectId, String memoryId) {
        return factStore.find(memoryId)
                .filter(m -> m.scope() == MemoryScope.PROJECT && m.scopeId().equals(projectId)
                        && m.status() != MemoryFact.Status.DELETED)
                .orElseThrow(() -> new IllegalArgumentException("没有这条项目记忆"));
    }

    /** Stores the fact, keeps the knowledge index in step, and records who did what. */
    private void saveFact(MemoryFact fact, MemoryEvent.Action action, String before, String actor) {
        factStore.save(fact);
        if (knowledgeIndex != null) {
            try {
                if (fact.status() == MemoryFact.Status.ACTIVE) {
                    knowledgeIndex.changedPieces(KnowledgeSearchQuery.MEMORY_FACT, fact.id(), "项目记忆",
                            List.of(new KnowledgeIndex.Piece(fact.category(), fact.text())), null, null,
                            fact.scopeId(), fact.updatedAt());
                } else {
                    knowledgeIndex.removed(KnowledgeSearchQuery.MEMORY_FACT, fact.id());
                }
            } catch (RuntimeException e) {
                // The memory itself is saved; only its search copy is behind.
                log.warn("project memory {} not indexed: {}", fact.id(), e.getMessage());
            }
        }
        eventStore.append(new MemoryEvent(UUID.randomUUID().toString(), MemoryScope.PROJECT, fact.scopeId(),
                fact.id(), action, before, fact.text(), actor, null, Instant.now()));
    }

    /** The project file migration: files recorded in a project before shared folders existed go to its root. */
    public int mountLegacyFiles() {
        int n = 0;
        for (Project p : store.list()) {
            for (String fileId : items.items(ProjectItemKind.FILE, p.id())) {
                boolean live = files.find(fileId).filter(f -> !f.deleted()).isPresent();
                if (live && !folders.projectsOfFile(fileId).contains(p.id())) {
                    folders.place(p.id(), fileId, "", "migrate");
                    n++;
                }
            }
        }
        return n;
    }

    // --- ProjectAccess ---

    @Override
    public List<String> agentsThroughProjects(String user) {
        if (user == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        store.projectsOf(user).forEach(pid -> out.addAll(items.items(ProjectItemKind.AGENT, pid)));
        return out;
    }

    @Override
    public boolean sharesProject(String agentId, String user) {
        return user != null && projectOfAgent(agentId).map(pid -> store.projectsOf(user).contains(pid)).orElse(false);
    }

    @Override
    public Optional<String> projectOfAgent(String agentId) {
        return agentId == null ? Optional.empty() : items.projectOf(ProjectItemKind.AGENT, agentId);
    }

    @Override
    public boolean isLead(String agentId) {
        return projectOfAgent(agentId).filter(pid -> agentId.equals(leadOf(pid))).isPresent();
    }

    @Override
    public boolean archived(String agentId) {
        return projectOfAgent(agentId).flatMap(store::find).map(Project::archived).orElse(false);
    }

    @Override
    public boolean visibleThroughProject(ProjectItemKind kind, String itemId, String user) {
        if (user == null || itemId == null) {
            return false;
        }
        List<String> mine = store.projectsOf(user);
        Set<String> departments = visibleDepartments(user);
        java.util.function.Predicate<String> visible = pid -> mine.contains(pid) || inItsDepartments(pid, departments);
        return items.projectOf(kind, itemId).filter(visible::test).isPresent()
                || (kind == ProjectItemKind.FILE && folders.projectsOfFile(itemId).stream().anyMatch(visible::test));
    }

    @Override
    public Set<String> filesThroughProjects(String user) {
        Set<String> out = new LinkedHashSet<>();
        if (user != null) {
            ownAndDepartmentProjects(user).forEach(pid -> out.addAll(filesIn(pid)));
        }
        return out;
    }

    @Override
    public void recordTask(String taskId, String agentId) {
        if (taskId != null) {
            projectOfAgent(agentId).ifPresent(pid -> items.assign(ProjectItemKind.TASK, taskId, pid));
        }
    }

    @Override
    public void recordFile(String fileId, String agentId, String taskId) {
        if (fileId == null) {
            return;
        }
        Optional<String> pid = taskId == null ? Optional.empty() : items.projectOf(ProjectItemKind.TASK, taskId);
        // An archived project is read-only: nothing new goes into it, not even an agent's output.
        pid.or(() -> projectOfAgent(agentId)).filter(p -> store.find(p).filter(Project::archived).isEmpty()).ifPresent(p -> {
            items.assign(ProjectItemKind.FILE, fileId, p);
            if (!folders.projectsOfFile(fileId).contains(p)) {
                folders.place(p, fileId, "", "auto"); // into the project's folders, at the root until someone files it
            }
        });
    }

    @Override
    public List<String> itemsInProject(String projectId, ProjectItemKind kind, String user) {
        if (projectId == null || user == null || !store.projectsOf(user).contains(projectId)) {
            return List.of();
        }
        return kind == ProjectItemKind.FILE ? filesIn(projectId) : items.items(kind, projectId);
    }

    /** Ids of the project's tasks (any status), latest first; internal use by the project SuperAgent's rounds. */
    public List<String> taskIdsOf(String projectId) {
        if (projectId == null) {
            return List.of();
        }
        return items.items(ProjectItemKind.TASK, projectId);
    }

    @Override
    public List<Project> projectsOf(String user) {
        if (user == null) {
            return List.of();
        }
        Set<String> mine = new LinkedHashSet<>(store.projectsOf(user));
        return store.list().stream().filter(p -> mine.contains(p.id())).toList();
    }

    @Override
    public boolean reviewer(String projectId, String user) {
        return projectId != null && user != null && store.members(projectId).stream()
                .anyMatch(m -> m.username().equals(user) && m.active() && m.reviewer());
    }

    @Override
    public String ownerOf(String projectId) {
        return projectId == null ? null : store.find(projectId).map(Project::owner).orElse(null);
    }

    @Override
    public List<String> reviewersOf(String projectId) {
        if (projectId == null) {
            return List.of();
        }
        return store.members(projectId).stream().filter(ProjectMember::active).filter(ProjectMember::reviewer)
                .map(ProjectMember::username).distinct().toList();
    }

    @Override
    public boolean canMerge(String projectId, String user) {
        return owns(projectId, user) || reviewer(projectId, user);
    }

    @Override
    public boolean member(String projectId, String user) {
        return projectId != null && user != null && store.projectsOf(user).contains(projectId);
    }

    @Override
    public boolean visible(String projectId, String user) {
        if (projectId == null || user == null) {
            return false;
        }
        return viewable(projectId, user);
    }

    @Override
    public Set<String> visibleAmong(java.util.Collection<String> projectIds, String user) {
        if (user == null || permissions == null || subjects == null) {
            return ProjectAccess.super.visibleAmong(projectIds, user);
        }
        com.superagent.core.permission.Subject subject;
        try {
            subject = subjects.resolve(user);
        } catch (RuntimeException e) {
            return Set.of(); // as in permitted
        }
        return permissions.allowed(subject, ProjectPermissions.VIEW, ProjectPermissions.TYPE, projectIds);
    }

    @Override
    public boolean canUse(String projectId, String user) {
        return member(projectId, user) && permitted(projectId, user, ProjectPermissions.USE);
    }

    @Override
    public boolean canReadMemories(String projectId, String user) {
        return canUse(projectId, user);
    }

    @Override
    public boolean owns(String projectId, String user) {
        return projectId != null && user != null && store.find(projectId).map(p -> user.equals(p.owner())).orElse(false);
    }

    @Override
    public boolean projectArchived(String projectId) {
        return projectId != null && store.find(projectId).map(Project::archived).orElse(false);
    }

    @Override
    public void requireWritable(String projectId, String user) {
        requireWritable(requireMember(projectId, user));
    }

    @Override
    public void forgetFile(String projectId, String fileId) {
        if (items.projectOf(ProjectItemKind.FILE, fileId).filter(projectId::equals).isPresent()) {
            items.unassign(ProjectItemKind.FILE, fileId);
        }
    }

    @Override
    public Optional<String> projectOfTask(String taskId) {
        return taskId == null ? Optional.empty() : items.projectOf(ProjectItemKind.TASK, taskId);
    }

    @Override
    public Map<String, String> projectsOfKind(ProjectItemKind kind) {
        return kind == null ? Map.of() : items.projectsOfKind(kind);
    }

    @Override
    public List<ProjectRepo> reposOfTask(String taskId) {
        return projectOfTask(taskId).map(context::repos).orElse(List.of());
    }

    @Override
    public List<ProjectRepo> reposOfAgent(String agentId) {
        return projectOfAgent(agentId).map(context::repos).orElse(List.of());
    }

    @Override
    public Optional<String> context(String agentId, String taskId) {
        return projectOfRun(agentId, taskId).flatMap(store::find).map(p -> buildContext(p, ProjectContextBuilder.MAX));
    }

    private Optional<String> projectOfRun(String agentId, String taskId) {
        return projectOfTask(taskId).or(() -> projectOfAgent(agentId));
    }

    private String buildContext(Project p, int max) {
        Map<String, ProjectFolder> byId = new HashMap<>();
        folders.list(p.id()).forEach(f -> byId.put(f.id(), f));
        List<ProjectContextBuilder.FileEntry> entries = new ArrayList<>();
        folders.placements(p.id()).forEach((fileId, folderId) -> files.find(fileId).filter(f -> !f.deleted()).ifPresent(f -> {
            String where = folderPath(byId.get(folderId), byId);
            String note = String.join(" · ", java.util.stream.Stream.of(where.isEmpty() ? null : "目录 " + where,
                    f.tags().isEmpty() ? null : "标签 " + String.join("、", f.tags())).filter(Objects::nonNull).toList());
            entries.add(new ProjectContextBuilder.FileEntry(f.id(), f.name(), note));
        }));
        return ProjectContextBuilder.build(p.name(), context.brief(p.id()).orElse(null), entries, context.repos(p.id()),
                factStore.list(MemoryScope.PROJECT, p.id(), true), recentTaskLines(p.id()), max);
    }

    /** The project's tasks, latest 30, one line each: what already exists, so an agent doesn't make it again. */
    private List<String> recentTaskLines(String projectId) {
        if (taskStore == null) {
            return List.of();
        }
        return items.items(ProjectItemKind.TASK, projectId).stream()
                .map(taskStore::findTask).flatMap(java.util.Optional::stream)
                .sorted(java.util.Comparator.comparing(com.superagent.core.task.Task::createdAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .limit(30)
                .map(t -> "- [" + t.id() + "] " + t.title() + "（" + t.status().name().toLowerCase(java.util.Locale.ROOT)
                        + "）")
                .toList();
    }

    private static String folderPath(ProjectFolder f, Map<String, ProjectFolder> byId) {
        List<String> names = new ArrayList<>();
        for (ProjectFolder at = f; at != null; at = at.parentId() == null ? null : byId.get(at.parentId())) {
            names.add(0, at.name());
        }
        return String.join("/", names);
    }

    /** Files mounted in the project's folders, plus any recorded there before folders existed. */
    private List<String> filesIn(String projectId) {
        Set<String> out = new LinkedHashSet<>(folders.placements(projectId).keySet());
        out.addAll(items.items(ProjectItemKind.FILE, projectId));
        return new ArrayList<>(out);
    }

    // --- overview, cost and budget ---

    /** The project at a glance: work counts, this month's spend against its budget, where the money went. */
    public com.superagent.api.project.ProjectOverviewDto overview(String id, String user) {
        requireVisible(id, user);
        java.util.Set<String> taskIds = new java.util.LinkedHashSet<>(items.items(ProjectItemKind.TASK, id));
        java.util.List<com.superagent.core.task.Task> tasks = new ArrayList<>();
        if (taskStore != null) {
            for (String taskId : taskIds) {
                taskStore.findTask(taskId).ifPresent(tasks::add);
            }
        }
        int running = 0, done = 0, failed = 0;
        Map<String, com.superagent.core.task.Task> taskById = new HashMap<>();
        for (com.superagent.core.task.Task t : tasks) {
            taskById.put(t.id(), t);
            if (t.status() == com.superagent.core.task.TaskStatus.DONE) {
                done++;
            } else if (t.status() == com.superagent.core.task.TaskStatus.ERROR) {
                failed++;
            } else if (t.status() == com.superagent.core.task.TaskStatus.RUNNING
                    || t.status() == com.superagent.core.task.TaskStatus.PENDING) {
                running++;
            }
        }
        int reqTodo = 0, reqDoing = 0, reqDone = 0;
        if (requirementStore != null) {
            for (com.superagent.core.requirement.Requirement r
                    : requirementStore.list(com.superagent.core.requirement.RequirementSource.scopeOf(id))) {
                switch (r.status()) {
                    case TODO -> reqTodo++;
                    case DOING -> reqDoing++;
                    case DONE -> reqDone++;
                    default -> { }
                }
            }
        }
        Instant now = Instant.now();
        Instant monthStart = now.atZone(java.time.ZoneOffset.UTC).toLocalDate().withDayOfMonth(1)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        BigDecimal monthSpend = BigDecimal.ZERO;
        Map<String, BigDecimal> byDay = new java.util.TreeMap<>();
        Map<String, BigDecimal> byAgent = new java.util.LinkedHashMap<>();
        Map<String, BigDecimal> byTask = new java.util.LinkedHashMap<>();
        if (usageStore != null) {
            for (com.superagent.core.usage.UsageRecord u : usageStore.between(null, monthStart, now)) {
                if (!id.equals(u.projectId()) || u.costUsd() == null || u.localAccount()) {
                    continue;
                }
                BigDecimal cost = BigDecimal.valueOf(u.costUsd());
                monthSpend = monthSpend.add(cost);
                String day = u.at().atZone(java.time.ZoneOffset.UTC).toLocalDate().toString();
                byDay.merge(day, cost, BigDecimal::add);
                if (u.agentId() != null) {
                    byAgent.merge(u.agentId(), cost, BigDecimal::add);
                }
                if (u.taskId() != null) {
                    byTask.merge(u.taskId(), cost, BigDecimal::add);
                }
            }
        }
        List<com.superagent.api.project.ProjectOverviewDto.SpendDay> days = byDay.entrySet().stream()
                .map(e -> new com.superagent.api.project.ProjectOverviewDto.SpendDay(e.getKey(), e.getValue())).toList();
        List<com.superagent.api.project.ProjectOverviewDto.SpendAgent> agentRows = byAgent.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                .map(e -> new com.superagent.api.project.ProjectOverviewDto.SpendAgent(e.getKey(),
                        agents.find(e.getKey()).map(Agent::name).orElse(e.getKey()), e.getValue()))
                .toList();
        List<com.superagent.api.project.ProjectOverviewDto.SpendTask> taskRows = byTask.entrySet().stream()
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                .map(e -> new com.superagent.api.project.ProjectOverviewDto.SpendTask(e.getKey(),
                        taskById.getOrDefault(e.getKey(), null) == null ? e.getKey()
                                : taskById.get(e.getKey()).title(), e.getValue()))
                .toList();
        return new com.superagent.api.project.ProjectOverviewDto(id, monthStart, tasks.size(), running, done, failed,
                reqTodo, reqDoing, reqDone, monthSpend, budget(id), days, agentRows, taskRows);
    }

    /** The project's monthly budget (USD), or null when none is set. Anyone who can read the project sees it. */
    public BigDecimal budget(String projectId) {
        if (settings == null) {
            return null;
        }
        String v = settings.all().get(budgetKey(projectId));
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Only the owner sets the monthly budget; null takes it away. */
    public BigDecimal setBudget(String id, String user, BigDecimal amount) {
        requireOwner(id, user);
        if (amount != null && amount.signum() < 0) {
            throw new IllegalArgumentException("预算不能是负数");
        }
        if (settings == null) {
            throw new IllegalStateException("项目预算不可用");
        }
        settings.put(budgetKey(id), amount == null ? null : amount.stripTrailingZeros().toPlainString());
        return amount;
    }

    @Override
    public String budgetRefusal(String projectId) {
        BigDecimal cap = projectId == null ? null : budget(projectId);
        if (cap == null || usageStore == null) {
            return null;
        }
        Instant now = Instant.now();
        Instant monthStart = now.atZone(java.time.ZoneOffset.UTC).toLocalDate().withDayOfMonth(1)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        BigDecimal spent = BigDecimal.ZERO;
        for (com.superagent.core.usage.UsageRecord u : usageStore.between(null, monthStart, now)) {
            if (projectId.equals(u.projectId()) && u.costUsd() != null && !u.localAccount()) {
                spent = spent.add(BigDecimal.valueOf(u.costUsd()));
            }
        }
        return spent.compareTo(cap) < 0 ? null
                : "项目本月预算已用完，暂停新建任务；在跑的任务会跑完，请在项目设置里调整预算。";
    }

    private static String budgetKey(String projectId) {
        return "project.budget." + projectId;
    }

    // --- helpers ---

    private Project require(String id) {
        return store.find(id).orElseThrow(() -> new ProjectNotFoundException(id));
    }

    /** Reading: a member, or someone in one of the project's departments. Changing anything still needs membership. */
    private Project requireVisible(String id, String user) {
        Project p = require(id);
        if (!visible(id, user)) {
            throw new ProjectNotFoundException(id); // someone else's project reads as "not found"
        }
        return p;
    }

    /** The departments the person is in; empty when the project has no departments or the organisation isn't wired. */
    private Set<String> visibleDepartments(String user) {
        if (visibility == null || org == null || user == null) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        org.memberships().stream().filter(m -> m.userId().equals(user)).forEach(m -> ids.add(m.departmentId()));
        return ids;
    }

    /** Projects the user is a member of, and those their departments may read. */
    private Set<String> ownAndDepartmentProjects(String user) {
        Set<String> out = new LinkedHashSet<>(store.projectsOf(user));
        Set<String> departments = visibleDepartments(user);
        if (!departments.isEmpty()) {
            visibility.all().forEach((projectId, ids) -> {
                if (ids.stream().anyMatch(departments::contains)) {
                    out.add(projectId);
                }
            });
        }
        return out;
    }

    private boolean inItsDepartments(String projectId, Set<String> departments) {
        return visibility != null && !departments.isEmpty()
                && visibility.list(projectId).stream().anyMatch(departments::contains);
    }

    /** The owner decides who else may read the project: the departments they pick, empty for members only. */
    public ProjectDto setDepartments(String id, String user, List<String> departmentIds) {
        Project p = requireOwner(id, user);
        if (visibility != null) {
            Set<String> known = new LinkedHashSet<>();
            if (org != null) {
                org.departments().forEach(d -> known.add(d.id()));
            }
            List<String> chosen = (departmentIds == null ? List.<String>of() : departmentIds).stream()
                    .filter(known::contains).distinct().toList();
            visibility.save(id, chosen);
        }
        return toDto(p, user);
    }

    /**
     * Working in the project: a member (the relation can't come from a rule), and the company's permissions allow it.
     * A member a rule keeps out can still read the project when viewing is allowed; then this says forbidden.
     */
    private Project requireMember(String id, String user) {
        Project p = require(id);
        if (user == null || !store.projectsOf(user).contains(id)) {
            throw new ProjectNotFoundException(id); // someone else's project reads as "not found"
        }
        if (!permitted(id, user, ProjectPermissions.USE)) {
            if (viewable(id, user)) {
                throw new ProjectForbiddenException("公司的权限设置不允许你在这个项目里操作");
            }
            throw new ProjectNotFoundException(id);
        }
        return p;
    }

    private Project requireOwner(String id, String user) {
        Project p = requireMember(id, user);
        if (!Objects.equals(p.owner(), user)) {
            throw new ProjectForbiddenException("只有项目负责人能做这个操作");
        }
        if (!permitted(id, user, ProjectPermissions.MANAGE)) {
            throw new ProjectForbiddenException("公司的权限设置不允许你管理这个项目");
        }
        return p;
    }

    private static Project requireWritable(Project p) {
        if (p.archived()) {
            throw new ProjectArchivedException();
        }
        return p;
    }

    private List<String> memberNames(String id) {
        return store.members(id).stream().map(ProjectMember::username).toList();
    }

    private ProjectDto toDto(Project p, String viewer) {
        List<ProjectDto.Member> members = store.members(p.id()).stream()
                .sorted(Comparator.comparing((ProjectMember m) -> !m.username().equals(p.owner())))
                .map(m -> new ProjectDto.Member(m.username(), displayName(m.username()), m.username().equals(p.owner()),
                        m.role().name().toLowerCase(java.util.Locale.ROOT)))
                .toList();
        String lead = leadOf(p.id());
        return new ProjectDto(p.id(), p.name(), p.description(), p.owner(), displayName(p.owner()),
                p.status().name().toLowerCase(), Objects.equals(p.owner(), viewer), members, departmentsOf(p.id()), lead,
                items.items(ProjectItemKind.TASK, p.id()).size(), filesIn(p.id()).size(),
                p.createdAt(), p.updatedAt(), p.archivedAt());
    }

    private List<ProjectDto.Department> departmentsOf(String projectId) {
        if (visibility == null || org == null) {
            return List.of();
        }
        Map<String, String> names = new HashMap<>();
        org.departments().forEach(d -> names.put(d.id(), d.name()));
        return visibility.list(projectId).stream().map(id -> new ProjectDto.Department(id, names.getOrDefault(id, id)))
                .toList();
    }

    /** The project's lead agent (the one agent it has), or null. */
    public String leadOf(String projectId) {
        return items.items(ProjectItemKind.AGENT, projectId).stream()
                .filter(id -> agents.find(id).filter(a -> a.status() != AgentStatus.DELETED).isPresent()).findFirst().orElse(null);
    }

    private ProjectRepoDto toDto(ProjectRepo r) {
        return new ProjectRepoDto(r.id(), r.name(), r.location(), r.defaultBranch(), r.delivery(), r.purpose(), r.updatedBy(),
                r.updatedBy() == null ? null : displayName(r.updatedBy()), r.updatedAt(), r.agentId(), agentName(r.agentId()),
                null, r.mergeRole());
    }

    private ProjectBriefDto toDto(ProjectBrief b) {
        return new ProjectBriefDto(b.goal(), b.background(), b.norms(), b.glossary(), b.updatedBy(),
                b.updatedBy() == null ? null : displayName(b.updatedBy()), b.updatedAt(), b.agentId(), agentName(b.agentId()));
    }

    private String agentName(String agentId) {
        return agentId == null ? null : agents.find(agentId).map(Agent::name).orElse(null);
    }

    private ProjectMemoryDto toDto(MemoryFact m) {
        return new ProjectMemoryDto(m.id(), m.category(), m.text(), m.sourceRef(), m.createdBy(),
                m.createdBy() == null ? null : displayName(m.createdBy()), m.pinned(), m.createdAt(), m.updatedAt());
    }

    private String displayName(String userId) {
        return users.findById(userId).map(u -> u.displayName() != null && !u.displayName().isBlank() ? u.displayName()
                : u.username()).orElse(userId);
    }

    private static String name(String name) {
        String n = blank(name);
        if (n == null) {
            throw new IllegalArgumentException("请填写项目名称");
        }
        if (n.length() > NAME_MAX) {
            throw new IllegalArgumentException("项目名称最多 " + NAME_MAX + " 个字");
        }
        return n;
    }

    private static String required(String s, String message, int max) {
        String v = blank(s);
        if (v == null) {
            throw new IllegalArgumentException(message);
        }
        if (v.length() > max) {
            throw new IllegalArgumentException("最多 " + max + " 个字：" + v.substring(0, Math.min(20, v.length())) + "…");
        }
        return v;
    }

    private static String limit(String s, int max, String what) {
        if (s != null && s.length() > max) {
            throw new IllegalArgumentException(what + "最多 " + max + " 个字");
        }
        return s;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /**
     * Employee handover: projects owned by {@code fromUserId} move to {@code toUserId}; the leaving
     * person's memberships are deactivated; the successor is ensured as an active member/owner.
     */
    public int transferOwnership(String fromUserId, String toUserId) {
        if (fromUserId == null || toUserId == null || fromUserId.equals(toUserId)) {
            return 0;
        }
        Instant now = Instant.now();
        int moved = 0;
        for (Project p : store.list()) {
            boolean owned = Objects.equals(p.owner(), fromUserId);
            boolean member = store.members(p.id()).stream()
                    .anyMatch(m -> m.username().equals(fromUserId) && m.active());
            if (!owned && !member) {
                continue;
            }
            if (owned) {
                store.save(p.withOwner(toUserId));
                moved++;
            }
            store.members(p.id()).stream()
                    .filter(m -> m.username().equals(fromUserId) && m.active())
                    .findFirst()
                    .ifPresent(m -> store.saveMember(new ProjectMember(p.id(), fromUserId, m.addedBy(), false,
                            m.createdAt(), now)));
            boolean successorIn = store.members(p.id()).stream()
                    .anyMatch(m -> m.username().equals(toUserId) && m.active());
            if (owned || member) {
                if (!successorIn) {
                    store.saveMember(new ProjectMember(p.id(), toUserId, fromUserId, true, now, now));
                }
            }
        }
        return moved;
    }
}
