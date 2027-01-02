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
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.files.FilePermissions;
import com.superagent.files.FileService;
import com.superagent.glossary.GlossaryService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Who may see a ledger row, and which of its fields. Source permissions decide; an administrator may see metadata of
 * every row.
 */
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
    private final GlossaryService glossary;

    public AssetAccess(UserStore users, FileService files, WorkFileStore fileStore, AgentStore agents,
                       AgentPermissions agentAccess, SkillStore skills, SkillPermissions skillAccess,
                       KnowledgeBaseStore knowledge, KnowledgeBasePermissions knowledgeAccess,
                       CompanyMemoryService companyMemory, ProjectAccess projects, GlossaryService glossary) {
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
        this.glossary = glossary;
    }

    public boolean admin(String user) {
        return users.findById(user).map(User::isAdmin).orElse(false);
    }

    /** What one request asks about one person; each source answer is looked up at most once. */
    Viewer viewer(String user) {
        return new Viewer(user);
    }

    static Map<String, Object> extra(AssetItem item) {
        return AssetJson.read(item.extraJson());
    }

    final class Viewer {

        private final String user;
        private final boolean known;
        private final boolean admin;
        private final Set<String> readableFiles = new HashSet<>();
        private final Map<String, WorkFile> trash = new HashMap<>();
        private final Set<String> trashedFiles = new HashSet<>();
        private Map<String, Agent> agentById;
        private Set<String> usableAgents;
        private Set<String> viewableSkills;
        private Map<String, KnowledgeBase> baseById;
        private Boolean companyMemoryReadable;
        private final Map<String, Boolean> baseView = new HashMap<>();
        private final Map<String, Boolean> projectView = new HashMap<>();
        private final Map<String, Boolean> projectMemory = new HashMap<>();

        private Viewer(String user) {
            User account = users.findById(user).orElse(null);
            this.user = user;
            this.known = account != null;
            this.admin = account != null && account.isAdmin();
        }

        boolean admin() {
            return admin;
        }

        /** Source ids of every file this person may see a row for, in the trash or not. */
        Set<String> visibleFiles() {
            FilePermissions.Visible visible = files.visible(user);
            Set<String> out = new HashSet<>(visible.readable());
            out.addAll(visible.trashed());
            return out;
        }

        /** Looks up the files behind {@code items} together; a file row is only judged after this. */
        Viewer load(Collection<AssetItem> items) {
            List<WorkFile> rows = fileStore.findAll(items.stream().filter(i -> i.kind() == AssetKind.FILE)
                    .map(AssetItem::sourceId).toList());
            FilePermissions.Visible visible = files.visible(user, rows);
            readableFiles.addAll(visible.readable());
            trashedFiles.addAll(visible.trashed());
            rows.stream().filter(WorkFile::deleted).forEach(f -> trash.put(f.id(), f));
            lookUpProjects(items);
            return this;
        }

        /** List visibility: employees see what they can use; their own SuperAgent stays off the default list. */
        boolean canSeeRow(AssetItem item) {
            if (admin) {
                return true;
            }
            return switch (item.kind()) {
                case FILE -> readableFiles.contains(item.sourceId()) || trashedFiles.contains(item.sourceId());
                case AGENT -> !Boolean.TRUE.equals(extra(item).get("super")) && canSeeContent(item);
                case MEMORY -> !ownSuperAgentMemory(item) && canSeeContent(item);
                default -> canSeeContent(item);
            };
        }

        /** Whether the source object itself can be opened. Administrators do not gain content access here. */
        boolean canSeeContent(AssetItem item) {
            if (user == null || item.status() == AssetStatus.RETIRED) {
                return false;
            }
            return switch (item.kind()) {
                case FILE -> readableFiles.contains(item.sourceId());
                case AGENT -> agentVisible(item.sourceId());
                case MEMORY -> memoryVisible(item);
                case SKILL, WORK_TYPE -> skillVisible(item.sourceId());
                case PROJECT -> projectVisible(item.sourceId());
                case GLOSSARY -> glossary == null ? item.projectId() == null && known
                        : glossary.canRead(item.projectId(), user);
                case KNOWLEDGE_BASE -> knowledgeVisible(item.sourceId());
            };
        }

        /**
         * The project a row may be shown in: being able to read a file says nothing about the project it was put in,
         * so an employee only learns of projects they can view.
         */
        boolean mayKnowProject(String projectId) {
            return projectId != null && (admin || projectVisible(projectId));
        }

        /** Looks up together which of these projects the person can view. */
        void lookUpProjects(Collection<AssetItem> items) {
            Set<String> ids = items.stream().map(AssetItem::projectId).filter(Objects::nonNull)
                    .filter(id -> !projectView.containsKey(id)).collect(Collectors.toSet());
            if (!admin && projects != null && !ids.isEmpty()) {
                Set<String> visible = projects.visibleAmong(ids, user);
                ids.forEach(id -> projectView.put(id, visible.contains(id)));
            }
        }

        /** The stored display fields as this person may see them: the one place rows lose or gain a field. */
        Map<String, Object> shownExtra(AssetItem item) {
            Map<String, Object> shown = new HashMap<>(extra(item));
            if (item.kind() == AssetKind.PROJECT && !admin && !projectMemoryReadable(item.sourceId())) {
                shown.remove("memoryCount");
            }
            if (item.kind() == AssetKind.FILE && (item.status() == AssetStatus.DELETED
                    || Boolean.TRUE.equals(shown.get("deleted")))) {
                WorkFile deleted = trash.get(item.sourceId());
                shown.put("restoreAllowed", deleted != null && files.canRestore(deleted, user));
            }
            return shown;
        }

        private boolean ownSuperAgentMemory(AssetItem item) {
            Map<String, Object> extra = extra(item);
            Agent agent = "AGENT".equals(extra.get("scope")) ? agents().get(String.valueOf(extra.get("scopeId"))) : null;
            return agent != null && agent.isSuper() && user.equals(agent.owner());
        }

        private boolean agentVisible(String id) {
            if (usableAgents == null) {
                usableAgents = agentAccess.permitted(user, agents().values(), AgentPermissions.USE);
            }
            return usableAgents.contains(id);
        }

        private boolean memoryVisible(AssetItem item) {
            Map<String, Object> extra = extra(item);
            String scopeId = String.valueOf(extra.get("scopeId"));
            return switch (String.valueOf(extra.get("scope"))) {
                case "AGENT" -> agentVisible(scopeId);
                case "PROJECT" -> projectMemoryReadable(scopeId);
                case "COMPANY" -> companyMemoryReadable();
                default -> false;
            };
        }

        private boolean companyMemoryReadable() {
            if (companyMemoryReadable == null) {
                companyMemoryReadable = companyMemory.canRead(user);
            }
            return companyMemoryReadable;
        }

        private boolean projectVisible(String id) {
            return projects != null && projectView.computeIfAbsent(id, key -> projects.visible(key, user));
        }

        private boolean projectMemoryReadable(String id) {
            return projects != null && projectMemory.computeIfAbsent(id, key -> projects.canReadMemories(key, user));
        }

        private boolean skillVisible(String id) {
            if (viewableSkills == null) {
                viewableSkills = skillAccess.permitted(user, skills.list(), SkillPermissions.VIEW);
            }
            return viewableSkills.contains(id);
        }

        private boolean knowledgeVisible(String id) {
            if (baseById == null) {
                baseById = byId(knowledge.list(), KnowledgeBase::id);
            }
            KnowledgeBase base = baseById.get(id);
            return base != null && base.enabled() && baseView.computeIfAbsent(id,
                    key -> knowledgeAccess.permits(user, key, KnowledgeBasePermissions.VIEW));
        }

        private Map<String, Agent> agents() {
            if (agentById == null) {
                agentById = byId(agents.list(), Agent::id);
            }
            return agentById;
        }
    }

    private static <T> Map<String, T> byId(List<T> rows, Function<T, String> id) {
        return rows.stream().collect(Collectors.toMap(id, Function.identity(), (a, b) -> a));
    }
}
