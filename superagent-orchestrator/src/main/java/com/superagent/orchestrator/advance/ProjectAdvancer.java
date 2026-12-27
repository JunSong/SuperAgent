package com.superagent.orchestrator.advance;

import com.superagent.core.advancement.AdvanceCandidate;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItemAdvancer;
import com.superagent.core.advancement.WorkItemType;
import com.superagent.core.notice.Notice;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.project.ProjectStore;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementStore;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.settings.RequirementSettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The project SuperAgent's first version: execution-level reporting only. Once a day a project that has something
 * waiting on a person gets one report on its owner's to-do page — requirements waiting for a decision, tasks that
 * failed or sat untouched — so the owner sees where the project is stuck without opening every task. Planning
 * (creating agents and tasks, splitting work, changing scope) stays with the owner; that gate comes later.
 *
 * <p>The scan is bounded: it reads the company's waiting requirements, tasks and project items once and runs at most
 * every ten minutes per company.
 */
@Component
public class ProjectAdvancer implements WorkItemAdvancer {

    /** A running or waiting task untouched this long is reported as stuck. */
    static final Duration STALE_TASK = Duration.ofHours(6);
    static final Duration SCAN_EVERY = Duration.ofMinutes(10);
    private static final int REQUIREMENT_LIMIT = 200;
    private static final int LISTED = 3;

    private final ProjectStore projects;
    private final ProjectItemStore items;
    private final TaskStore tasks;
    private final RequirementStore requirements;
    private final NoticeStore notices;
    private RequirementSettingsService requirementSettings; // null in tests: built-in requirements
    /** When each company was last scanned; one report per project per day is enough, no need to look every tick. */
    private final Map<String, Instant> lastScan = new java.util.concurrent.ConcurrentHashMap<>();

    public ProjectAdvancer(ProjectStore projects, ProjectItemStore items, TaskStore tasks,
                           RequirementStore requirements, NoticeStore notices) {
        this.projects = projects;
        this.items = items;
        this.tasks = tasks;
        this.requirements = requirements;
        this.notices = notices;
    }

    @Autowired(required = false)
    void setRequirementSettings(RequirementSettingsService requirementSettings) {
        this.requirementSettings = requirementSettings;
    }

    @Override
    public WorkItemType type() {
        return WorkItemType.PROJECT;
    }

    @Override
    public List<AdvanceCandidate> waiting() {
        Instant now = Instant.now();
        String company = TenantContext.current().orElse("");
        Instant last = lastScan.get(company);
        if (last != null && last.plus(SCAN_EVERY).isAfter(now)) {
            return List.of();
        }
        lastScan.put(company, now);

        Map<String, List<Requirement>> waitingByProject = new LinkedHashMap<>();
        if (requirementSettings == null || !requirementSettings.external()) {
            for (Requirement r : requirements.needingYou(REQUIREMENT_LIMIT)) {
                if (r.projectId() != null && !r.projectId().isBlank() && r.needsYou() != null) {
                    waitingByProject.computeIfAbsent(r.projectId(), k -> new ArrayList<>()).add(r);
                }
            }
        }
        Map<String, String> projectOfTask = items.projectsOfKind(ProjectItemKind.TASK);
        Map<String, List<Task>> stuckByProject = new LinkedHashMap<>();
        for (Task t : tasks.listTasks()) {
            if (t.status() == TaskStatus.DONE || t.status() == TaskStatus.DELETED || t.status() == TaskStatus.STOPPED) {
                continue;
            }
            boolean waits = t.status() == TaskStatus.NEEDS_CONFIRMATION || t.status() == TaskStatus.ERROR;
            boolean stalled = (t.status() == TaskStatus.RUNNING || t.status() == TaskStatus.WAITING
                    || t.status() == TaskStatus.PENDING)
                    && t.updatedAt() != null && t.updatedAt().isBefore(now.minus(STALE_TASK));
            String projectId = projectOfTask.get(t.id());
            if ((waits || stalled) && projectId != null) {
                stuckByProject.computeIfAbsent(projectId, k -> new ArrayList<>()).add(t);
            }
        }

        String day = String.valueOf(now.getEpochSecond() / 86_400);
        List<AdvanceCandidate> out = new ArrayList<>();
        for (Project p : projects.list()) {
            if (p.archived() || p.owner() == null || p.owner().isBlank()) {
                continue;
            }
            List<Requirement> waiting = waitingByProject.getOrDefault(p.id(), List.of());
            List<Task> stuck = stuckByProject.getOrDefault(p.id(), List.of());
            if (waiting.isEmpty() && stuck.isEmpty()) {
                continue;
            }
            boolean decide = !waiting.isEmpty() || stuck.stream()
                    .anyMatch(t -> t.status() == TaskStatus.NEEDS_CONFIRMATION || t.status() == TaskStatus.ERROR);
            out.add(new AdvanceCandidate(type(), p.id(), p.owner(), p.id(), "项目「" + p.name() + "」",
                    decide ? WaitKind.APPROVAL : WaitKind.STALE, "project:" + p.id() + ":" + day,
                    reason(p, waiting, stuck)));
        }
        return out;
    }

    private static String reason(Project p, List<Requirement> waiting, List<Task> stuck) {
        StringBuilder sb = new StringBuilder("项目「").append(p.name()).append("」");
        if (!waiting.isEmpty()) {
            sb.append("有 ").append(waiting.size()).append(" 条需求在等人拍板：")
                    .append(String.join("、", waiting.stream().limit(LISTED).map(ProjectAdvancer::requirementText).toList()));
            if (waiting.size() > LISTED) {
                sb.append(" 等");
            }
        }
        if (!stuck.isEmpty()) {
            if (!waiting.isEmpty()) {
                sb.append("；");
            }
            sb.append(stuck.size()).append(" 个任务卡住或失败：")
                    .append(String.join("、", stuck.stream().limit(LISTED).map(ProjectAdvancer::taskText).toList()));
            if (stuck.size() > LISTED) {
                sb.append(" 等");
            }
        }
        return sb.append("。点开项目看详情。").toString();
    }

    private static String requirementText(Requirement r) {
        String what = switch (r.needsYou()) {
            case APPROVE -> "等你批准";
            case CONFIRM_DONE -> "等你确认做完";
            case STUCK -> "任务反复失败，等你决定怎么继续";
            case SCOPE_CHANGE -> "项目 SuperAgent 提议改范围，等你确认";
        };
        return r.label() + "「" + r.title() + "」" + what;
    }

    private static String taskText(Task t) {
        String state = switch (t.status()) {
            case NEEDS_CONFIRMATION -> "等你确认";
            case ERROR -> "失败";
            case RUNNING -> "很久没有动静";
            case WAITING -> "等子任务";
            case PENDING -> "还没开始";
            default -> t.status().name().toLowerCase();
        };
        return "「" + t.title() + "」" + state;
    }

    @Override
    public boolean remind(AdvanceCandidate item, String reason) {
        String key = "project:" + item.refId();
        String title = item.title() == null || item.title().isBlank() ? "项目推进" : item.title();
        Notice.Kind kind = item.kind() == WaitKind.APPROVAL ? Notice.Kind.CONFIRM : Notice.Kind.NOTICE;
        Notice existing = notices.findByKey(item.owner(), key).orElse(null);
        if (existing != null) {
            notices.save(existing.with(kind, Notice.State.OPEN, title, reason, "SuperAgent"));
        } else {
            Instant now = Instant.now();
            notices.save(new Notice(UUID.randomUUID().toString(), item.owner(), key, kind, Notice.State.OPEN, title,
                    reason, "SuperAgent", "project", item.refId(), now, now));
        }
        return true;
    }
}
