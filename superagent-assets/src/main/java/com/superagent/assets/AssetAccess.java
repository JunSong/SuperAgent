package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseStore;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.skill.Skill;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.files.FileService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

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
    private ProjectAccess projects;

    public AssetAccess(UserStore users, FileService files, WorkFileStore fileStore, AgentStore agents,
                       AgentPermissions agentAccess, SkillStore skills, SkillPermissions skillAccess,
                       KnowledgeBaseStore knowledge, KnowledgeBasePermissions knowledgeAccess,
                       CompanyMemoryService companyMemory) {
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
    }

    @Autowired(required = false)
    void setProjects(ProjectAccess projects) {
        this.projects = projects;
    }

    public boolean admin(String user) {
        return users.findById(user).map(User::isAdmin).orElse(false);
    }

    /** Whether the source object itself is visible. Administrators do not gain content access here. */
    public boolean canSeeContent(String user, AssetItem item) {
        if (user == null || item == null || item.status() == com.superagent.core.asset.AssetStatus.RETIRED) {
            return false;
        }
        return switch (item.kind()) {
            case FILE -> fileVisible(user, item.sourceId());
            case AGENT -> agentVisible(user, item, false);
            case MEMORY -> memoryVisible(user, item);
            case SKILL, WORK_TYPE -> skillVisible(user, item.sourceId());
            case PROJECT -> projectVisible(user, item.sourceId());
            case GLOSSARY -> glossaryVisible(user, item);
            case KNOWLEDGE_BASE -> knowledgeVisible(user, item.sourceId());
        };
    }

    /** List visibility: employees see what they can use; their own SuperAgent stays off the default list. */
    public boolean canSeeRow(String user, AssetItem item) {
        if (admin(user)) {
            return true;
        }
        if (item.kind() == AssetKind.AGENT && Boolean.TRUE.equals(extra(item).get("super"))) {
            return false;
        }
        if (item.kind() == AssetKind.MEMORY && "AGENT".equals(extra(item).get("scope"))) {
            Agent agent = agents.find(String.valueOf(extra(item).get("scopeId"))).orElse(null);
            if (agent != null && agent.isSuper() && user.equals(agent.owner())) {
                return false;
            }
        }
        return canSeeContent(user, item);
    }

    private boolean fileVisible(String user, String id) {
        WorkFile file = fileStore.find(id).orElse(null);
        if (file == null) {
            return false;
        }
        return file.deleted() ? files.canSeeDeleted(id, user) : files.canRead(id, user);
    }

    private boolean agentVisible(String user, AssetItem item, boolean includeOwnSuper) {
        Agent agent = agents.find(item.sourceId()).orElse(null);
        if (agent == null) {
            return false;
        }
        if (agent.isSuper() && !includeOwnSuper && user.equals(agent.owner()) && !admin(user)) {
            return false;
        }
        return agentAccess.permits(user, agent, AgentPermissions.USE);
    }

    private boolean memoryVisible(String user, AssetItem item) {
        Map<String, Object> extra = extra(item);
        String scope = String.valueOf(extra.get("scope"));
        String scopeId = String.valueOf(extra.get("scopeId"));
        return switch (scope) {
            case "AGENT" -> {
                Agent agent = agents.find(scopeId).orElse(null);
                yield agent != null && agentAccess.permits(user, agent, AgentPermissions.USE)
                        && !(agent.isSuper() && user.equals(agent.owner()));
            }
            case "PROJECT" -> projectVisible(user, scopeId);
            case "COMPANY" -> companyMemory.canRead(user);
            default -> false;
        };
    }

    private boolean skillVisible(String user, String id) {
        Skill skill = skills.find(id).filter(s -> !s.deleted()).orElse(null);
        return skill != null && skillAccess.permits(user, skill, SkillPermissions.VIEW);
    }

    private boolean projectVisible(String user, String id) {
        return projects != null && projects.visible(id, user);
    }

    private boolean glossaryVisible(String user, AssetItem item) {
        if (item.projectId() == null) {
            return users.findById(user).isPresent();
        }
        return projects != null && projects.member(item.projectId(), user);
    }

    private boolean knowledgeVisible(String user, String id) {
        KnowledgeBase base = knowledge.find(id).orElse(null);
        return base != null && base.enabled() && knowledgeAccess.permits(user, id, KnowledgeBasePermissions.VIEW);
    }

    static Map<String, Object> extra(AssetItem item) {
        return AssetJson.read(item.extraJson());
    }
}
