package com.superagent.assets;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.file.ProjectFolderStore;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.glossary.GlossaryStore;
import com.superagent.core.glossary.GlossaryTerm;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseKind;
import com.superagent.core.knowledge.KnowledgeBaseStore;
import com.superagent.core.memory.MemoryFactStore;
import com.superagent.core.memory.MemoryScope;
import com.superagent.core.memory.MemorySummary;
import com.superagent.core.memory.MemorySummaryStore;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.project.ProjectStore;
import com.superagent.core.skill.Skill;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.worktypes.WorkTypes;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Reads every phase-1 source and projects it onto ledger drafts. */
@Component
class AssetSources {

    private final WorkFileStore files;
    private final AgentStore agents;
    private final AgentMemberStore members;
    private final SkillStore skills;
    private final ProjectStore projects;
    private final ProjectItemStore projectItems;
    private final ProjectFolderStore projectFolders;
    private final GlossaryStore glossary;
    private final KnowledgeBaseStore knowledge;
    private final MemoryFactStore facts;
    private final MemorySummaryStore summaries;

    AssetSources(WorkFileStore files, AgentStore agents, AgentMemberStore members, SkillStore skills,
                 ProjectStore projects, ProjectItemStore projectItems, ProjectFolderStore projectFolders,
                 GlossaryStore glossary, KnowledgeBaseStore knowledge, MemoryFactStore facts,
                 MemorySummaryStore summaries) {
        this.files = files;
        this.agents = agents;
        this.members = members;
        this.skills = skills;
        this.projects = projects;
        this.projectItems = projectItems;
        this.projectFolders = projectFolders;
        this.glossary = glossary;
        this.knowledge = knowledge;
        this.facts = facts;
        this.summaries = summaries;
    }

    List<AssetDraft> all() {
        List<AssetDraft> out = new ArrayList<>();
        files(out);
        agents(out);
        skills(out);
        projects(out);
        glossary(out);
        knowledge(out);
        memory(out);
        return out;
    }

    private void files(List<AssetDraft> out) {
        Map<String, String> inProject = projectItems.projectsOfKind(ProjectItemKind.FILE);
        Map<String, String> mounted = mountedProjects();
        List<WorkFile> all = new ArrayList<>(files.listAll());
        all.addAll(files.listDeleted());
        for (WorkFile f : all) {
            String projectId = inProject.get(f.id());
            if (projectId == null) {
                projectId = mounted.get(f.id());
            }
            Map<String, Object> extra = AssetJson.fields();
            extra.put("kind", f.kind() == null ? null : f.kind().name());
            extra.put("origin", f.origin());
            extra.put("storage", f.storage());
            extra.put("agentId", f.agentId());
            extra.put("taskId", f.taskId());
            extra.put("deleted", f.deleted());
            extra.put("openView", f.deleted() ? "trash" : "knowledge");
            extra.put("openId", f.id());
            AssetStatus status = f.deleted() ? AssetStatus.DELETED : AssetStatus.ACTIVE;
            out.add(new AssetDraft(AssetKind.FILE, f.id(), f.name(),
                    projectId == null ? AssetLayer.PERSONAL : AssetLayer.PROJECT, projectId, f.owner(), status,
                    f.updatedAt(), AssetJson.write(extra)));
        }
    }

    /** Smallest project id when a file sits in more than one project's folders. */
    private Map<String, String> mountedProjects() {
        Map<String, String> out = new HashMap<>();
        for (Project p : projects.list()) {
            for (String fileId : projectFolders.placements(p.id()).keySet()) {
                out.merge(fileId, p.id(), (a, b) -> a.compareTo(b) <= 0 ? a : b);
            }
        }
        return out;
    }

    private void agents(List<AssetDraft> out) {
        for (Agent a : agents.list()) {
            if (a.status() == AgentStatus.DELETED) {
                continue;
            }
            Map<String, Object> extra = AssetJson.fields();
            extra.put("super", a.isSuper());
            extra.put("suspended", a.status() == AgentStatus.SUSPENDED);
            extra.put("members", members.members(a.id()).size());
            extra.put("memoryCount", facts.countActive(MemoryScope.AGENT, a.id()));
            extra.put("openView", "chat");
            extra.put("openId", a.id());
            out.add(new AssetDraft(AssetKind.AGENT, a.id(), a.name(), AssetLayer.PERSONAL, null, a.owner(),
                    AssetStatus.ACTIVE, a.updatedAt(), AssetJson.write(extra)));
        }
    }

    private void skills(List<AssetDraft> out) {
        for (Skill s : skills.list()) {
            if (s.deleted()) {
                continue;
            }
            boolean workType = WorkTypes.isWorkType(s.content());
            String owner = personalOwner(s);
            Map<String, Object> extra = AssetJson.fields();
            extra.put("space", s.space());
            extra.put("category", s.category());
            extra.put("enabled", s.enabled());
            extra.put("builtIn", owner == null && "system".equals(s.createdBy()));
            extra.put("openView", "skills");
            extra.put("openId", s.id());
            out.add(new AssetDraft(workType ? AssetKind.WORK_TYPE : AssetKind.SKILL, s.id(), s.name(),
                    owner == null ? AssetLayer.COMPANY : AssetLayer.PERSONAL, null,
                    owner == null ? null : owner, AssetStatus.ACTIVE, s.updatedAt(), AssetJson.write(extra)));
        }
    }

    private void projects(List<AssetDraft> out) {
        for (Project p : projects.list()) {
            Map<String, Object> extra = AssetJson.fields();
            extra.put("members", projects.members(p.id()).size());
            extra.put("files", projectItems.items(ProjectItemKind.FILE, p.id()).size());
            extra.put("memoryCount", facts.countActive(MemoryScope.PROJECT, p.id()));
            extra.put("openView", "projects");
            extra.put("openId", p.id());
            AssetStatus status = p.archived() ? AssetStatus.ARCHIVED : AssetStatus.ACTIVE;
            out.add(new AssetDraft(AssetKind.PROJECT, p.id(), p.name(), AssetLayer.PROJECT, p.id(), p.owner(),
                    status, p.updatedAt(), AssetJson.write(extra)));
        }
    }

    private void glossary(List<AssetDraft> out) {
        addGlossary(out, null, "company", AssetLayer.COMPANY, null, null);
        for (Project p : projects.list()) {
            addGlossary(out, p.id(), "project:" + p.id(), AssetLayer.PROJECT, p.id(), p.owner());
        }
    }

    private void addGlossary(List<AssetDraft> out, String projectId, String sourceId, AssetLayer layer,
                             String container, String owner) {
        List<GlossaryTerm> terms = glossary.list(projectId);
        if (projectId != null && terms.isEmpty()) {
            return;
        }
        Instant updated = terms.stream().map(GlossaryTerm::updatedAt).max(Instant::compareTo).orElse(null);
        Map<String, Object> extra = AssetJson.fields();
        extra.put("terms", terms.size());
        extra.put("openView", projectId == null ? "knowledge" : "projects");
        extra.put("openId", projectId);
        String title = projectId == null ? "公司术语表" : projects.find(projectId).map(Project::name).orElse(projectId) + " 术语表";
        out.add(new AssetDraft(AssetKind.GLOSSARY, sourceId, title, layer, container, owner, AssetStatus.ACTIVE,
                updated, AssetJson.write(extra)));
    }

    private void knowledge(List<AssetDraft> out) {
        for (KnowledgeBase b : knowledge.list()) {
            if (!b.enabled() || b.kind() == KnowledgeBaseKind.BUILTIN) {
                continue;
            }
            Map<String, Object> extra = AssetJson.fields();
            extra.put("kind", b.kind().name());
            extra.put("health", b.health());
            extra.put("openView", "knowledge");
            extra.put("openId", b.id());
            out.add(new AssetDraft(AssetKind.KNOWLEDGE_BASE, b.id(), b.name(), AssetLayer.COMPANY, null, null,
                    AssetStatus.ACTIVE, b.updatedAt(), AssetJson.write(extra)));
        }
    }

    private void memory(List<AssetDraft> out) {
        for (Agent a : agents.list()) {
            if (a.status() != AgentStatus.DELETED) {
                addMemory(out, MemoryScope.AGENT, a.id(), a.name() + " 的记忆", AssetLayer.PERSONAL, null, a.owner());
            }
        }
        for (Project p : projects.list()) {
            addMemory(out, MemoryScope.PROJECT, p.id(), p.name() + " 的记忆", AssetLayer.PROJECT, p.id(), p.owner());
        }
        String company = TenantContext.require();
        addMemory(out, MemoryScope.COMPANY, company, "公司记忆", AssetLayer.COMPANY, null, null);
    }

    private void addMemory(List<AssetDraft> out, MemoryScope scope, String scopeId, String title, AssetLayer layer,
                           String projectId, String owner) {
        int count = facts.countActive(scope, scopeId);
        Optional<MemorySummary> summary = summaries.find(scope, scopeId);
        if (count == 0 && summary.isEmpty()) {
            return;
        }
        Instant updated = summary.map(MemorySummary::updatedAt).orElse(null);
        Map<String, Object> extra = AssetJson.fields();
        extra.put("scope", scope.name());
        extra.put("scopeId", scopeId);
        extra.put("facts", count);
        extra.put("memory", true);
        extra.put("openView", scope == MemoryScope.AGENT ? "chat" : scope == MemoryScope.PROJECT ? "projects" : "settings");
        extra.put("openId", scope == MemoryScope.COMPANY ? "memory" : scopeId);
        out.add(new AssetDraft(AssetKind.MEMORY, scope.name() + ":" + scopeId, title, layer, projectId, owner,
                AssetStatus.ACTIVE, updated, AssetJson.write(extra)));
    }

    private static String personalOwner(Skill s) {
        String space = s.space();
        return space != null && space.startsWith("personal:") ? space.substring("personal:".length()) : null;
    }
}
