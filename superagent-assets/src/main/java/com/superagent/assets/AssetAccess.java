package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseStore;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.skill.Skill;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.files.FileService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Who may see a ledger row. Source permissions decide; an administrator may see metadata of every row. */
@Component
public class AssetAccess {

    private final UserStore users;
    private final FileService files;
    private final WorkFileStore fileStore;
    private final AgentStore agents;
    private final AgentPermissions agentAccess;
    private final SkillStore skills;
    private final SkillPermissions skillAccess;
    private final KnowledgeBaseStore knowledge;
    private final KnowledgeBasePermissions knowledgeAccess;
    private final CompanyMemoryService companyMemory;
    private final ProjectAccess projects;

    public AssetAccess(UserStore users, FileService files, WorkFileStore fileStore, AgentStore agents,
                       AgentPermissions agentAccess, SkillStore skills, SkillPermissions skillAccess,
                       KnowledgeBaseStore knowledge, KnowledgeBasePermissions knowledgeAccess,
                       CompanyMemoryService companyMemory, ProjectAccess projects) {
        this.users = users;
        this.files = files;
        this.fileStore = fileStore;
        this.agents = agents;
        this.agentAccess = agentAccess;
        this.skills = skills;
        this.skillAccess = skillAccess;
        this.knowledge = knowledge;
        this.knowledgeAccess = knowledgeAccess;
        this.companyMemory = companyMemory;
        this.projects = projects;
    }

    public boolean admin(String user) {
        return users.findById(user).map(User::isAdmin).orElse(false);
    }

    /** Loads the source rows this request will check, so list and summary do not query per ledger row. */
    public Viewer viewer(String user) {
        boolean admin = admin(user);
        Map<String, WorkFile> live = new HashMap<>();
        Map<String, WorkFile> trash = new HashMap<>();
        for (WorkFile f : fileStore.listAll()) {
            live.put(f.id(), f);
        }
        for (WorkFile f : fileStore.listDeleted()) {
            trash.put(f.id(), f);
        }
        Map<String, Agent> agentById = new HashMap<>();
        for (Agent a : agents.list()) {
            agentById.put(a.id(), a);
        }
        Map<String, Skill> skillById = new HashMap<>();
        for (Skill s : skills.list()) {
            skillById.put(s.id(), s);
        }
        Map<String, KnowledgeBase> bases = new HashMap<>();
        for (KnowledgeBase b : knowledge.list()) {
            bases.put(b.id(), b);
        }
        Set<String> visibleProjects = new HashSet<>();
        if (projects != null) {
            for (Project p : projects.projectsOf(user)) {
                visibleProjects.add(p.id());
            }
        }
        boolean knownUser = users.findById(user).isPresent();
        boolean companyMemoryReadable = companyMemory.canRead(user);
        return new Viewer(user, admin, live, trash, agentById, skillById, bases, visibleProjects, knownUser,
                companyMemoryReadable, new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>());
    }

    /** Whether the source object itself is visible. Administrators do not gain content access here. */
    public boolean canSeeContent(String user, AssetItem item) {
        return canSeeContent(viewer(user), item);
    }

    boolean canSeeContent(Viewer viewer, AssetItem item) {
        if (viewer.user() == null || item == null || item.status() == AssetStatus.RETIRED) {
            return false;
        }
        return switch (item.kind()) {
            case FILE -> fileVisible(viewer, item.sourceId());
            case AGENT -> agentVisible(viewer, item.sourceId());
            case MEMORY -> memoryVisible(viewer, item);
            case SKILL, WORK_TYPE -> skillVisible(viewer, item.sourceId());
            case PROJECT -> projectVisible(viewer, item.sourceId());
            case GLOSSARY -> glossaryVisible(viewer, item);
            case KNOWLEDGE_BASE -> knowledgeVisible(viewer, item.sourceId());
        };
    }

    /** List visibility: employees see what they can use; their own SuperAgent stays off the default list. */
    public boolean canSeeRow(String user, AssetItem item) {
        return canSeeRow(viewer(user), item);
    }

    boolean canSeeRow(Viewer viewer, AssetItem item) {
        if (viewer.admin()) {
            return true;
        }
        if (item.kind() == AssetKind.AGENT && Boolean.TRUE.equals(extra(item).get("super"))) {
            return false;
        }
        if (item.kind() == AssetKind.MEMORY && "AGENT".equals(extra(item).get("scope"))) {
            Agent agent = viewer.agents().get(String.valueOf(extra(item).get("scopeId")));
            if (agent != null && agent.isSuper() && viewer.user().equals(agent.owner())) {
                return false;
            }
        }
        return canSeeContent(viewer, item);
    }

    private boolean fileVisible(Viewer viewer, String id) {
        WorkFile live = viewer.liveFiles().get(id);
        if (live != null) {
            return viewer.fileRead().computeIfAbsent(id, key -> files.canRead(live, viewer.user()));
        }
        WorkFile deleted = viewer.trash().get(id);
        return deleted != null && viewer.fileTrash().computeIfAbsent(id, key -> files.canSeeDeleted(deleted, viewer.user()));
    }

    private boolean agentVisible(Viewer viewer, String id) {
        Agent agent = viewer.agents().get(id);
        return agent != null && viewer.agentUse().computeIfAbsent(id,
                key -> agentAccess.permits(viewer.user(), agent, AgentPermissions.USE));
    }

    private boolean memoryVisible(Viewer viewer, AssetItem item) {
        Map<String, Object> extra = extra(item);
        String scope = String.valueOf(extra.get("scope"));
        String scopeId = String.valueOf(extra.get("scopeId"));
        return switch (scope) {
            case "AGENT" -> agentVisible(viewer, scopeId);
            case "PROJECT" -> projectVisible(viewer, scopeId);
            case "COMPANY" -> viewer.companyMemoryReadable();
            default -> false;
        };
    }

    private boolean skillVisible(Viewer viewer, String id) {
        Skill skill = viewer.skills().get(id);
        if (skill == null || skill.deleted()) {
            return false;
        }
        return viewer.skillView().computeIfAbsent(id,
                key -> skillAccess.permits(viewer.user(), skill, SkillPermissions.VIEW));
    }

    private boolean projectVisible(Viewer viewer, String id) {
        if (viewer.visibleProjects().contains(id)) {
            return true;
        }
        return projects != null && projects.visible(id, viewer.user());
    }

    private boolean glossaryVisible(Viewer viewer, AssetItem item) {
        if (item.projectId() == null) {
            return viewer.knownUser();
        }
        return projectVisible(viewer, item.projectId())
                || (projects != null && projects.member(item.projectId(), viewer.user()));
    }

    private boolean knowledgeVisible(Viewer viewer, String id) {
        KnowledgeBase base = viewer.bases().get(id);
        return base != null && base.enabled()
                && knowledgeAccess.permits(viewer.user(), id, KnowledgeBasePermissions.VIEW);
    }

    static Map<String, Object> extra(AssetItem item) {
        return AssetJson.read(item.extraJson());
    }

    record Viewer(
            String user,
            boolean admin,
            Map<String, WorkFile> liveFiles,
            Map<String, WorkFile> trash,
            Map<String, Agent> agents,
            Map<String, Skill> skills,
            Map<String, KnowledgeBase> bases,
            Set<String> visibleProjects,
            boolean knownUser,
            boolean companyMemoryReadable,
            Map<String, Boolean> fileRead,
            Map<String, Boolean> fileTrash,
            Map<String, Boolean> agentUse,
            Map<String, Boolean> skillView) {
    }
}
