package com.superagent.orchestrator;

import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.project.ProjectCommand;
import com.superagent.project.ProjectCommandService;
import com.superagent.project.ProjectService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Feeds a project's command queue from what happens in the project outside the chat box: a person's changes to its
 * requirements, and a project task finishing (done or failed). The project SuperAgent's background round reads the
 * queue and folds these into tasks, requirements or memory (docs/superagent-project.html §9).
 */
@Component
public class ProjectCommandFeeder {

    private static final Logger log = LoggerFactory.getLogger(ProjectCommandFeeder.class);
    private static final int MAX_RESULT = 4000;

    private final ProjectCommandService commands;
    private final ProjectService projects;

    public ProjectCommandFeeder(ProjectCommandService commands, ProjectService projects) {
        this.commands = commands;
        this.projects = projects;
    }

    /** A person changed a requirement of a project (created, edited, moved, approved, asked). */
    @EventListener
    public void onRequirement(NoticeEvents.RequirementChanged e) {
        if (e.projectId() == null || e.projectId().isBlank()) {
            return;
        }
        String label = e.label() == null || e.label().isBlank() ? "#" + e.key() : e.label();
        StringBuilder sb = new StringBuilder("需求 ").append(label).append("「").append(e.title()).append("」：")
                .append(actionLabel(e.action()));
        if (e.detail() != null && !e.detail().isBlank()) {
            sb.append("（").append(e.detail()).append("）");
        }
        if (e.reason() != null && !e.reason().isBlank()) {
            sb.append("，说明：").append(e.reason());
        }
        enqueue(e.projectId(), ProjectCommand.SOURCE_REQUIREMENT, e.actor(), sb.toString(),
                "requirement:" + e.eventId());
    }

    /** A project task finished: done (with its result) or failed (with the error). */
    @EventListener
    public void onTask(NoticeEvents.TaskStatusChanged e) {
        if (e.retrying() || e.repeated()) {
            return;
        }
        boolean done = "done".equals(e.status());
        boolean failed = "error".equals(e.status());
        if (!done && !failed) {
            return;
        }
        String projectId = e.taskId() == null ? null : projects.projectOfTask(e.taskId()).orElse(null);
        if (projectId == null) {
            return;
        }
        String content = done
                ? "任务「" + e.title() + "」完成了" + (e.result() == null || e.result().isBlank() ? ""
                        : "，结果是：\n" + clip(e.result()))
                : "任务「" + e.title() + "」失败了" + (e.error() == null || e.error().isBlank() ? "" : "：" + clip(e.error()));
        enqueue(projectId, ProjectCommand.SOURCE_TASK, e.owner(), content,
                "task:" + e.taskId() + ":" + e.status());
    }

    /** The person a task was handed to turned it down: the project SuperAgent rearranges it or escalates to its owner. */
    @EventListener
    public void onHumanTask(NoticeEvents.HumanTaskChanged e) {
        if (!"rejected".equals(e.state()) || e.taskId() == null) {
            return;
        }
        String projectId = projects.projectOfTask(e.taskId()).orElse(null);
        if (projectId == null) {
            return;
        }
        String reason = e.reason() == null || e.reason().isBlank() ? "" : "，原因：" + clip(e.reason());
        String who = e.assigneeId() == null || e.assigneeId().isBlank() ? "对方" : e.assigneeId();
        enqueue(projectId, ProjectCommand.SOURCE_HUMAN, e.assigneeId(),
                "人类任务「" + e.title() + "」（任务 " + e.taskId() + "）被 " + who + " 拒绝了" + reason
                        + "。请重新安排（换人、拆小、调整范围或自己接手），或升级给所有者。",
                "human-rejected:" + e.taskId());
    }

    /** The person a task was handed to did not accept it in time: same return to the project SuperAgent. */
    @EventListener
    public void onHumanTaskOverdue(NoticeEvents.HumanTaskOverdue e) {
        if (e.taskId() == null) {
            return;
        }
        String projectId = projects.projectOfTask(e.taskId()).orElse(null);
        if (projectId == null) {
            return;
        }
        String who = e.assigneeId() == null || e.assigneeId().isBlank() ? "对方" : e.assigneeId();
        enqueue(projectId, ProjectCommand.SOURCE_HUMAN, null,
                "人类任务「" + e.title() + "」（任务 " + e.taskId() + "）派给 " + who + " 后超过 " + e.hours()
                        + " 小时仍未接受。请重新安排（换人、拆小、调整范围或自己接手），或升级给所有者。",
                "human-overdue:" + e.taskId());
    }

    private void enqueue(String projectId, String source, String sender, String content, String key) {
        try {
            commands.enqueue(projectId, source, sender, content, key);
        } catch (RuntimeException failed) {
            // Archived projects, or anything else: the queue is a convenience for the SuperAgent, never a failure of
            // the requirement or task change that triggered it.
            log.debug("project {}: {} not queued ({}): {}", projectId, source, key, failed.getMessage());
        }
    }

    private static String actionLabel(String action) {
        if (action == null) {
            return "变化";
        }
        return switch (action) {
            case "CREATED" -> "新建了需求";
            case "EDITED" -> "修改了需求";
            case "STATUS" -> "改了状态";
            case "APPROVED" -> "批准了需求";
            case "REJECTED" -> "拒绝了需求";
            case "DONE" -> "确认做完";
            case "NOT_DONE" -> "说还没做完";
            case "CONTINUE" -> "让继续做";
            case "ASKED" -> "需求需要人看";
            case "DELETED" -> "删除了需求";
            default -> action;
        };
    }

    private static String clip(String text) {
        return text.length() > MAX_RESULT ? text.substring(0, MAX_RESULT) + "…" : text;
    }
}
