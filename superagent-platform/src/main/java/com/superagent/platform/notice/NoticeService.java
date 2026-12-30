package com.superagent.platform.notice;

import com.superagent.api.notice.NoticeDto;
import com.superagent.api.notice.NoticeStatsDto;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.automation.AutomationStore;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxTodo;
import com.superagent.core.inbox.InboxTodoStore;
import com.superagent.core.notice.Notice;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.proxyconfirm.ConfirmType;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.task.AssigneeType;
import com.superagent.core.task.HumanTaskState;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.CompanyStarted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The to-do home page. Modules publish {@link NoticeEvents} when something happens; this turns them
 * into items: a task waiting or failed → "needs confirmation", a task an agent finished → "done", a
 * to-do the secretary extracted → "to do", an invitation → "notice". One item per thing (its key), so a
 * task's item moves from waiting to done rather than piling up; settling the thing at its source
 * (confirming the task, approving the plan) closes the item. Items are kept until the user ignores them.
 */
@Service
public class NoticeService {

    private static final Logger log = LoggerFactory.getLogger(NoticeService.class);
    private static final int LIST_LIMIT = 500;
    private static final String BACKFILLED = "notice.backfilled";

    private final NoticeStore store;
    private final AgentStore agents;
    private final AutomationStore automations;
    private final TaskStore tasks;
    private final InboxTodoStore todos;
    private final EventSourceStore sources;
    private final SystemSettingStore settings;
    private final ApplicationEventPublisher publisher;
    private final ZoneId zone;

    public NoticeService(NoticeStore store, AgentStore agents, AutomationStore automations, TaskStore tasks,
                         InboxTodoStore todos, EventSourceStore sources, SystemSettingStore settings,
                         ApplicationEventPublisher publisher,
                         @Value("${superagent.notice.timezone:Asia/Shanghai}") String timezone) {
        this.zone = ZoneId.of(timezone);
        this.store = store;
        this.agents = agents;
        this.automations = automations;
        this.tasks = tasks;
        this.todos = todos;
        this.sources = sources;
        this.settings = settings;
        this.publisher = publisher;
    }

    // --- the page ---

    public List<NoticeDto> list(String owner) {
        return current(owner).stream().map(NoticeService::toDto).toList();
    }

    /**
     * Open items from the to-do list; finished work counted from the user's tasks themselves, so work done
     * before the to-do page existed counts too. Periods are in the configured zone; weeks start on Monday.
     */
    public NoticeStatsDto stats(String owner) {
        List<Notice> items = current(owner);
        int confirm = (int) items.stream().filter(n -> n.kind() == Notice.Kind.CONFIRM && n.state() == Notice.State.OPEN).count();
        int todo = (int) items.stream().filter(n -> n.kind() == Notice.Kind.ACTION && n.state() == Notice.State.OPEN).count();
        int unread = (int) items.stream().filter(n -> n.kind() == Notice.Kind.NOTICE && n.state() == Notice.State.OPEN).count();
        LocalDate today = LocalDate.now(zone);
        Instant dayStart = today.atStartOfDay(zone).toInstant();
        Instant weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant();
        Instant monthStart = today.withDayOfMonth(1).atStartOfDay(zone).toInstant();
        List<Instant> finished = tasks.listTasks().stream()
                .filter(t -> owner.equals(t.createdBy()) && t.status() == TaskStatus.DONE)
                .map(t -> t.finishedAt() != null ? t.finishedAt() : t.updatedAt()).filter(Objects::nonNull).toList();
        return new NoticeStatsDto(confirm, todo, unread,
                finished.stream().filter(t -> !t.isBefore(dayStart)).count(),
                finished.stream().filter(t -> !t.isBefore(weekStart)).count(),
                finished.stream().filter(t -> !t.isBefore(monthStart)).count(),
                finished.size());
    }

    /** "Read" a finished-work item or heads-up; mark a decision / to-do as handled. */
    public NoticeDto markDone(String owner, String id) {
        return toDto(save(require(owner, id).withState(Notice.State.DONE)));
    }

    /** The user won't act on it; the module that owns the thing may follow (e.g. dismiss the inbox to-do). */
    public NoticeDto ignore(String owner, String id) {
        Notice n = save(require(owner, id).withState(Notice.State.IGNORED));
        publisher.publishEvent(new NoticeEvents.NoticeIgnored(owner, n.linkType(), n.linkId()));
        return toDto(n);
    }

    public NoticeDto reopen(String owner, String id) {
        return toDto(save(require(owner, id).withState(Notice.State.OPEN)));
    }

    /** Marks every open item of these kinds as read ("done" and "notice" items: nothing to decide). */
    public int markAllRead(String owner, Set<Notice.Kind> kinds) {
        int n = 0;
        for (Notice notice : store.list(owner, LIST_LIMIT)) {
            if (kinds.contains(notice.kind()) && notice.state() == Notice.State.OPEN) {
                save(notice.withState(Notice.State.DONE));
                n++;
            }
        }
        return n;
    }

    /**
     * A heads-up from the notification module, which only knows the interface: one item per key, updated in place.
     * Kept apart from the event listeners so no module has to depend on the to-do page's event vocabulary.
     */
    public void raise(String owner, String key, String title, String body, String actor, String linkType, String linkId) {
        guard(() -> upsert(owner, key, Notice.Kind.NOTICE, title, body, actor, linkType, linkId));
    }

    /** The thing behind a key no longer matters: the item leaves the page (kept, like a running task's). */
    public void settle(String owner, String key) {
        guard(() -> store.findByKey(owner, key).filter(n -> n.state() == Notice.State.OPEN)
                .ifPresent(n -> save(n.withState(Notice.State.DONE))));
    }

    // --- events → items. A failure here is logged, never thrown: a to-do item must not break the work it reports on. ---

    @EventListener
    public void onTask(NoticeEvents.TaskStatusChanged e) {
        guard(() -> {
            String key = "task:" + e.taskId();
            Optional<Notice> existing = store.findByKey(e.owner(), key);
            switch (e.status()) {
                case "pending" -> {
                    if (existing.isEmpty()) { // remember who started it, for the "done" item later
                        upsert(e.owner(), key, Notice.Kind.TRACK, e.title(), null, origin(e), "task", e.taskId());
                    }
                }
                case "waiting" -> { } // a complex task whose subtasks are running: still in hand
                case "running" -> existing.filter(n -> n.kind() == Notice.Kind.CONFIRM && n.state() == Notice.State.OPEN)
                        .ifPresent(n -> save(n.with(Notice.Kind.TRACK, Notice.State.OPEN, n.title(), null, n.actor())));
                case "needs_confirmation" -> upsert(e.owner(), key, Notice.Kind.CONFIRM, e.title(),
                        "等待你确认后继续", actor(existing, e), "task", e.taskId());
                case "error" -> upsert(e.owner(), key, Notice.Kind.CONFIRM, e.title(),
                        "执行失败" + (e.error() == null ? "" : "：" + e.error()), actor(existing, e), "task", e.taskId());
                case "done" -> upsert(e.owner(), key, Notice.Kind.DONE, e.title(), summary(e.result()),
                        actor(existing, e), "task", e.taskId());
                default -> existing.ifPresent(n -> save(n.withState(Notice.State.IGNORED))); // stopped / deleted
            }
            if (!"needs_confirmation".equals(e.status()) && !"error".equals(e.status())) {
                // The task moved on: SuperAgent's "couldn't confirm this for you" item no longer waits on the user.
                hideIfOpen(e.owner(), "proxyconfirm:refer:task:" + e.taskId());
            }
        });
    }

    @EventListener
    public void onPlan(NoticeEvents.PlanChanged e) {
        guard(() -> {
            String key = "plan:" + e.owner();
            if (e.open()) {
                upsert(e.owner(), key, Notice.Kind.CONFIRM, "SuperAgent 提交了一份计划，等你批准", e.summary(), "SuperAgent",
                        "superagent", e.planId());
            } else {
                store.findByKey(e.owner(), key).filter(n -> n.state() == Notice.State.OPEN)
                        .ifPresent(n -> save(n.withState(Notice.State.DONE)));
            }
        });
    }

    @EventListener
    public void onTodo(NoticeEvents.InboxTodoChanged e) {
        guard(() -> {
            String key = "todo:" + e.todoId();
            Notice.State state = switch (e.status()) {
                case "open" -> Notice.State.OPEN;
                case "dismissed" -> Notice.State.IGNORED;
                default -> Notice.State.DONE; // done, or handed to an agent as a task
            };
            String body = String.join("\n", Stream.of(e.detail(),
                    e.requester() == null ? null : "提出人：" + e.requester(), e.due() == null ? null : "截止：" + e.due(),
                    e.taskId() == null ? null : "已转成任务").filter(s -> s != null && !s.isBlank()).toList());
            Notice n = upsert(e.owner(), key, Notice.Kind.ACTION, e.title(), body.isEmpty() ? null : body,
                    "手动录入".equals(e.source()) ? "你" : e.source() == null ? "飞书" : "飞书 · " + e.source(), "todo", e.todoId());
            if (n.state() != state) {
                save(n.withState(state));
            }
        });
    }

    @EventListener
    public void onRequirement(NoticeEvents.RequirementNeedsYou e) {
        guard(() -> {
            String scope = e.projectId() == null ? "" : e.projectId();
            String key = "requirement:" + scope + ":" + e.key();
            if (e.needs() == null) {
                store.findByKey(e.owner(), key).filter(n -> n.state() == Notice.State.OPEN)
                        .ifPresent(n -> save(n.withState(Notice.State.DONE)));
                return;
            }
            String what = switch (e.needs()) {
                case "approve" -> "需求待批准";
                case "confirm_done" -> "请你确认需求是否做完";
                default -> "需求卡住了";
            };
            upsert(e.owner(), key, Notice.Kind.CONFIRM, what + "：" + e.label() + " " + e.title(), e.note(), "SuperAgent",
                    "requirement", scope + "|" + e.key());
        });
    }

    /**
     * A project task handed to a person: it waits on them until they take it, and a refusal or a block goes back to
     * whoever asked for the work. Two items, one for each side, each moving with the task's human state.
     */
    @EventListener
    public void onHumanTask(NoticeEvents.HumanTaskChanged e) {
        guard(() -> {
            String who = name(e.assigneeId(), "对方");
            String reason = e.reason() == null || e.reason().isBlank() ? "" : e.reason().strip();
            String askedBy = name(e.owner(), "负责人");
            if (e.assigneeId() != null) {
                String key = "human:" + e.taskId();
                if ("assigned".equals(e.state())) {
                    upsertIfChanged(e.assigneeId(), key, Notice.Kind.CONFIRM,
                            "「" + e.title() + "」派给你了，等你接",
                            "接了就按任务里的说明做；做不了就拒绝，并说明原因。", askedBy, "task", e.taskId());
                } else {
                    hideIfOpen(e.assigneeId(), key); // taken, blocked, finished or turned down: no longer waiting on them
                }
            }
            if (e.owner() == null || e.owner().equals(e.assigneeId())) {
                return;
            }
            String told = "human-told:" + e.taskId();
            switch (e.state()) {
                case "rejected" -> upsertIfChanged(e.owner(), told, Notice.Kind.CONFIRM,
                        "「" + e.title() + "」被 " + who + " 拒绝了",
                        (reason.isEmpty() ? "" : "原因：" + reason + "。") + "可以换个人派，或调整范围后重新派。",
                        who, "task", e.taskId());
                case "blocked" -> upsertIfChanged(e.owner(), told, Notice.Kind.CONFIRM,
                        "「" + e.title() + "」被 " + who + " 标为阻塞",
                        (reason.isEmpty() ? "" : "原因：" + reason + "。") + "处理好后请他继续，或改派别人。",
                        who, "task", e.taskId());
                case "done" -> upsertIfChanged(e.owner(), told, Notice.Kind.DONE,
                        "「" + e.title() + "」已完成", reason.isEmpty() ? null : reason, who, "task", e.taskId());
                default -> hideIfOpen(e.owner(), told); // assigned / accepted: nothing to tell the asker
            }
        });
    }

    /**
     * A task handed to a person that went past the accept time: remind them, and tell whoever asked so they can nudge,
     * reassign or take the task back (the project's SuperAgent gets the same signal as a command).
     */
    @EventListener
    public void onHumanTaskOverdue(NoticeEvents.HumanTaskOverdue e) {
        guard(() -> {
            String who = name(e.assigneeId(), "对方");
            String askedBy = name(e.owner(), "负责人");
            if (e.assigneeId() != null) {
                upsertIfChanged(e.assigneeId(), "human:" + e.taskId(), Notice.Kind.CONFIRM,
                        "「" + e.title() + "」派给你后 " + e.hours() + " 小时还没接",
                        "请尽快接受；做不了就拒绝，并说明原因。", askedBy, "task", e.taskId());
            }
            if (e.owner() == null || e.owner().equals(e.assigneeId())) {
                return;
            }
            upsertIfChanged(e.owner(), "human-told:" + e.taskId(), Notice.Kind.CONFIRM,
                    "「" + e.title() + "」派给 " + who + " 后 " + e.hours() + " 小时还没接",
                    "可以催一下对方、换个人派，或调整范围后重新派。", who, "task", e.taskId());
        });
    }

    /** A delivery that stopped for a person: the project owner and its reviewers wait until it is merged or sent back. */
    @EventListener
    public void onMergeWaiting(NoticeEvents.TaskMergeWaiting e) {
        guard(() -> {
            for (String user : mergeAudience(e.taskId(), e.owner())) {
                upsertIfChanged(user, "merge:" + e.taskId(), Notice.Kind.CONFIRM,
                        "「" + e.title() + "」等你合并",
                        mergeWhere(e.where()) + "检查和审查都过了，到任务里合并或退回。",
                        "编码任务", "task", e.taskId());
            }
        });
    }

    /**
     * A delivery that has waited for its merge past the limit: remind its project owner (who can always merge) and its
     * reviewers so the queue cannot stall on one unavailable reviewer.
     */
    @EventListener
    public void onMergeOverdue(NoticeEvents.TaskMergeOverdue e) {
        guard(() -> {
            java.util.Set<String> told = new java.util.LinkedHashSet<>();
            String projectId = projects == null ? null : projects.projectOfTask(e.taskId()).orElse(null);
            String owner = projectId == null ? null : projects.ownerOf(projectId);
            if (owner != null) {
                told.add(owner);
                upsertIfChanged(owner, "merge:" + e.taskId(), Notice.Kind.CONFIRM,
                        "「" + e.title() + "」等你合并已 " + e.hours() + " 小时",
                        mergeWhere(e.where()) + "检查和审查都过了；评审人还没合并。你是项目负责人，可以合并或退回，或催一下评审人。",
                        "编码任务", "task", e.taskId());
            }
            if (projectId != null) {
                for (String reviewer : projects.reviewersOf(projectId)) {
                    if (told.add(reviewer)) {
                        upsertIfChanged(reviewer, "merge:" + e.taskId(), Notice.Kind.CONFIRM,
                                "「" + e.title() + "」等你合并已 " + e.hours() + " 小时",
                                mergeWhere(e.where()) + "检查和审查都过了，到任务里合并或退回。",
                                "编码任务", "task", e.taskId());
                    }
                }
            }
            if (told.isEmpty() && e.owner() != null) {
                upsertIfChanged(e.owner(), "merge:" + e.taskId(), Notice.Kind.CONFIRM,
                        "「" + e.title() + "」等你合并已 " + e.hours() + " 小时",
                        mergeWhere(e.where()) + "检查和审查都过了，到任务里合并或退回。",
                        "编码任务", "task", e.taskId());
            }
        });
    }

    /** Who can merge this task: its project's owner and reviewers, else whoever started it. */
    private Set<String> mergeAudience(String taskId, String fallback) {
        Set<String> users = new LinkedHashSet<>();
        String projectId = projects == null ? null : projects.projectOfTask(taskId).orElse(null);
        if (projectId != null) {
            String owner = projects.ownerOf(projectId);
            if (owner != null) {
                users.add(owner);
            }
            users.addAll(projects.reviewersOf(projectId));
        }
        if (users.isEmpty() && fallback != null) {
            users.add(fallback);
        }
        return users;
    }

    private static String mergeWhere(String where) {
        return where == null || where.isBlank() ? "" : "在 " + where + "，";
    }

    @EventListener
    public void onShared(NoticeEvents.AgentShared e) {
        guard(() -> upsert(e.username(), "shared:" + e.agentId(), Notice.Kind.NOTICE,
                e.byName() + " 邀请你协作「" + e.agentName() + "」", "可以在 Agent 列表的「协作 Agent」里找到它", e.byName(),
                "agent", e.agentId()));
    }

    @EventListener
    public void onProxyConfirmed(NoticeEvents.ProxyConfirmed e) {
        guard(() -> {
            String label = typeLabel(e.type());
            String subject = "task".equals(e.objectType())
                    ? tasks.findTask(e.objectId()).map(t -> "任务「" + t.title() + "」").orElse("任务")
                    : e.objectType();
            String title = e.revoked() ? "你撤回了 SuperAgent 的代确认：" + subject + "的" + label
                    : "SuperAgent 已代你确认：" + subject + "的" + label;
            String trace = e.revoked() ? "已撤回。" + e.reason()
                    : "理由：" + e.reason() + (e.revocable() ? "\n不想这样处理的话，可以到任务里撤回。" : "\n不可撤回");
            upsert(e.owner(), "proxyconfirm:" + e.recordId(), e.revoked() ? Notice.Kind.CONFIRM : Notice.Kind.NOTICE,
                    title, trace, "SuperAgent",
                    e.revocable() && !e.revoked() ? "proxyconfirm" : e.objectType(),
                    e.revocable() && !e.revoked() ? e.recordId() : e.objectId());
        });
    }

    private static String typeLabel(String type) {
        try {
            return ConfirmType.valueOf(type).label();
        } catch (RuntimeException e) {
            return type;
        }
    }

    private com.superagent.core.user.UserStore users; // null in tests: no one to tell
    private NotificationPublisher notify; // null in tests: nothing to send outside
    private ProjectAccess projects; // null in tests: no projects

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotificationPublisher(NotificationPublisher notify) {
        this.notify = notify;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsers(com.superagent.core.user.UserStore users) {
        this.users = users;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(ProjectAccess projects) {
        this.projects = projects;
    }

    /** A person reaching 50 / 80 / 90 / 100% of this month's quota: one item per level, opening their usage. */
    @EventListener
    public void onQuota(NoticeEvents.QuotaReached e) {
        String title = e.percent() >= 100
                ? String.format("本月额度已用完（$%.2f / $%.2f），新对话和新任务暂停，%s 恢复", e.used(), e.limit(), e.resetsOn())
                : String.format("本月额度已用 %d%%（$%.2f / $%.2f），%s 重置", e.percent(), e.used(), e.limit(), e.resetsOn());
        String body = e.percent() >= 100 ? "在跑的回复和任务会继续跑完。需要更多额度请联系管理员。" : null;
        guard(() -> upsert(e.owner(), "quota:" + e.resetsOn() + ":" + e.percent(), Notice.Kind.NOTICE, title, body, "系统",
                "usage", null));
    }

    /** The admins hear when a channel's connection fails: messages may not arrive until it recovers. */
    @EventListener
    public void onChannelUnhealthy(NoticeEvents.ChannelUnhealthy e) {
        String label = com.superagent.core.inbox.EventSource.label(e.channel());
        String title = label + " 连接异常，消息可能收不到";
        String body = "原因：" + (e.reason() == null || e.reason().isBlank() ? "未知" : e.reason())
                + "。可到「办公软件」检查配置，或等它自动重连。";
        for (String admin : admins()) {
            guard(() -> upsert(admin, "channel-unhealthy:" + e.channel(), Notice.Kind.NOTICE, title, body,
                    "系统", "office-suites", null));
        }
    }

    /** The admins hear when conversations leave the default model, and when they're back on it (same item). */
    @EventListener
    public void onDefaultModel(NoticeEvents.DefaultModelChanged e) {
        Set<String> admins = admins();
        String title = e.down() ? "默认模型 " + e.defaultModel() + " 用不了，对话已自动改用 " + e.inUse()
                : "默认模型 " + e.defaultModel() + " 已恢复，对话已改回";
        String body = e.down() ? "用户无感知。原因：" + (e.reason() == null || e.reason().isBlank() ? "未知" : e.reason())
                + "。可到「模型 → 模型配置」检查它的 Key 和可用性，或到「系统设置 → 基础」换默认模型。" : null;
        for (String admin : admins) {
            guard(() -> upsert(admin, "default-model", Notice.Kind.NOTICE, title, body, "系统", null, null));
        }
    }

    /** One item per reason when the external requirement source's tools changed and an administrator must look again. */
    @EventListener
    public void onRequirementSource(NoticeEvents.RequirementSourceNeedsReview e) {
        String reason = e.reason() == null || e.reason().isBlank() ? "对方的工具定义变了" : e.reason();
        String key = "requirement-source:" + Integer.toHexString(reason.hashCode());
        for (String admin : admins()) {
            guard(() -> upsert(admin, key, Notice.Kind.CONFIRM, "需求来源需要重新确认",
                    reason + "。到「系统设置 → 需求来源」重新读取工具并确认。", "系统", "settings", null));
        }
    }

    /** What to call someone in an item's text: their display name, else their username, else {@code fallback}. */
    private String name(String userId, String fallback) {
        if (userId == null || users == null) {
            return fallback;
        }
        return users.findById(userId)
                .map(u -> u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName())
                .orElse(fallback);
    }

    private Set<String> admins() {
        Set<String> admins = new LinkedHashSet<>();
        if (users != null) {
            users.listUsers().stream().filter(u -> u.enabled() && u.isAdmin()).forEach(u -> admins.add(u.id()));
        }
        return admins;
    }

    /** One-time import of what was already waiting before the to-do page existed. */
    @EventListener(CompanyStarted.class)
    public void backfill() {
        if (settings.all().containsKey(BACKFILLED)) {
            return;
        }
        guard(() -> {
            Set<String> owners = new LinkedHashSet<>();
            for (Task t : tasks.listTasks()) {
                owners.add(t.createdBy());
                if (t.status() == TaskStatus.NEEDS_CONFIRMATION || t.status() == TaskStatus.ERROR) {
                    onTask(new NoticeEvents.TaskStatusChanged(t.id(), t.createdBy(), t.title(),
                            t.source().name().toLowerCase(Locale.ROOT), t.status().name().toLowerCase(Locale.ROOT),
                            t.error(), null));
                }
            }
            sources.listEnabled(EventSource.FEISHU).forEach(s -> owners.add(s.owner()));
            sources.listEnabled(EventSource.DINGTALK).forEach(s -> owners.add(s.owner()));
            for (String owner : owners) {
                for (InboxTodo t : todos.list(owner)) {
                    if (t.status() == InboxTodo.TodoStatus.OPEN) {
                        onTodo(new NoticeEvents.InboxTodoChanged(t.id(), owner, t.title(), t.detail(), t.requester(),
                                t.due(), t.source(), "open", t.taskId()));
                    }
                }
            }
            settings.put(BACKFILLED, "true");
        });
    }

    // --- helpers ---

    /**
     * The owner's items, with task decisions checked against the task itself: a task answered elsewhere (its
     * chat, the task page) or whose status event was missed no longer waits on the user, so it leaves the list.
     */
    private List<Notice> current(String owner) {
        return store.list(owner, LIST_LIMIT).stream().map(this::settleIfAnswered).map(this::settleHuman)
                .filter(n -> n.kind() != Notice.Kind.TRACK).toList();
    }

    private Notice settleIfAnswered(Notice n) {
        if (n.kind() != Notice.Kind.CONFIRM || n.state() != Notice.State.OPEN || !"task".equals(n.linkType())) {
            return n;
        }
        Task task = tasks.findTask(n.linkId()).orElse(null);
        if (task == null) {
            return n; // can't tell: leave it to the user rather than drop it
        }
        if (task.assigneeType() == AssigneeType.USER) {
            return n; // a person's task: its own states are settled below, its status stays pending until they finish
        }
        if (n.key().startsWith("proxyconfirm:refer:")) {
            n = clarifyProxyRefer(n, task);
        }
        return switch (task.status()) {
            case NEEDS_CONFIRMATION, ERROR -> n;
            case PENDING, RUNNING, WAITING -> save(n.with(Notice.Kind.TRACK, Notice.State.OPEN, n.title(), null, n.actor()));
            case DONE -> save(n.with(Notice.Kind.DONE, Notice.State.DONE, n.title(), "已完成", n.actor()));
            case STOPPED, DELETED -> save(n.withState(Notice.State.IGNORED));
        };
    }

    /** Items saved before the wording changed still read plainly: task title, kind in words, and why. */
    private Notice clarifyProxyRefer(Notice n, Task task) {
        String old = "SuperAgent 没有代你确认：";
        if (!n.title().startsWith(old)) {
            return n;
        }
        String code = n.title().substring(old.length()).trim();
        String label;
        try {
            label = ConfirmType.valueOf(code).label();
        } catch (RuntimeException e) {
            return n;
        }
        String title = "「" + task.title() + "」等你确认：" + label;
        String body = "SuperAgent 没有代你确认，原因：" + (n.body() == null || n.body().isBlank() ? "需要你处理" : n.body())
                + "。\n处理完这一项后任务会继续；也可以点「确认继续」按当前方案放行，或打开任务查看细节。";
        return save(n.with(Notice.Kind.CONFIRM, Notice.State.OPEN, title, body, n.actor()));
    }

    /**
     * A human task's items, checked against the task: one waits on the person only while it is still theirs to take,
     * one waits on whoever asked only while it is refused or blocked, and a delivery only while it waits to be merged.
     * The same events can be missed (a restart, another process's write), so what the task says wins.
     */
    private Notice settleHuman(Notice n) {
        if (n.kind() != Notice.Kind.CONFIRM || n.state() != Notice.State.OPEN || !"task".equals(n.linkType())) {
            return n;
        }
        String key = n.key();
        boolean mine = key.startsWith("human:");
        boolean told = key.startsWith("human-told:");
        if (!mine && !told && !key.startsWith("merge:")) {
            return n;
        }
        Task task = tasks.findTask(n.linkId()).orElse(null);
        if (task == null) {
            return n;
        }
        boolean waits = mine ? n.owner().equals(task.assigneeUserId()) && task.humanState() == HumanTaskState.ASSIGNED
                : told ? task.humanState() == HumanTaskState.REJECTED || task.humanState() == HumanTaskState.BLOCKED
                        || task.humanState() == HumanTaskState.ASSIGNED
                : task.mergeState() == MergeState.PENDING;
        return waits ? n : save(n.with(Notice.Kind.TRACK, Notice.State.OPEN, n.title(), null, n.actor()));
    }

    /** Who started a task: the agent that created it, the scheduled task, or the secretary. */
    private String origin(NoticeEvents.TaskStatusChanged e) {
        if (e.agentId() != null) {
            return agents.find(e.agentId()).map(Agent::name).orElse(null);
        }
        return switch (e.source() == null ? "" : e.source()) {
            // The run record is written just after the task is created, so at creation this is still null
            // and gets resolved when the task settles.
            case "automation" -> automations.findRunByTask(e.taskId()).flatMap(r -> automations.find(r.automationId()))
                    .map(a -> "定时任务 · " + a.name()).orElse(null);
            case "inbox" -> "秘书";
            default -> null;
        };
    }

    /** The start of the agent's final reply, as plain text: enough to know what came out without opening the task. */
    private static String summary(String result) {
        if (result == null || result.isBlank()) {
            return "已完成";
        }
        String plain = result.replaceAll("(?m)^#+\\s*", "").replaceAll("[*`>]", "").replaceAll("\\s+", " ").strip();
        return plain.length() <= 200 ? plain : plain.substring(0, 200) + "…";
    }

    private String actor(Optional<Notice> existing, NoticeEvents.TaskStatusChanged e) {
        String known = existing.map(Notice::actor).orElse(null);
        if (known != null) {
            return known;
        }
        String origin = origin(e);
        return origin == null && "automation".equals(e.source()) ? "定时任务" : origin;
    }

    private synchronized Notice upsert(String owner, String key, Notice.Kind kind, String title, String body, String actor,
                                       String linkType, String linkId) {
        Notice next = store.findByKey(owner, key)
                .map(n -> n.with(kind, Notice.State.OPEN, title, body, actor))
                .orElseGet(() -> new Notice(UUID.randomUUID().toString(), owner, key, kind, Notice.State.OPEN, title, body,
                        actor, linkType, linkId, Instant.now(), Instant.now()));
        Notice saved = save(next);
        // The item itself stays here; the notification module may also send it to the company's channels. Keys the
        // notification module raises (notify:…) and quota (already published there) are left out so nothing doubles.
        if (notify != null && kind != Notice.Kind.TRACK && !key.startsWith("notify:") && !key.startsWith("quota:")) {
            notify.publish(NotificationMessage.notice("notice",
                            kind == Notice.Kind.CONFIRM ? NotificationSeverity.MINOR : NotificationSeverity.INFO,
                            title, body, "notice:" + owner + ":" + key + ":" + kind.name())
                    .withRecipient(owner).withInapp(false));
        }
        return saved;
    }

    /**
     * As {@link #upsert}, but leaves an item the user already settled alone while it still says the same thing: the
     * sources that report a state over and over (a task still waiting on its person) must not reopen it every time.
     */
    private Notice upsertIfChanged(String owner, String key, Notice.Kind kind, String title, String body, String actor,
                                   String linkType, String linkId) {
        Optional<Notice> existing = store.findByKey(owner, key);
        if (existing.isPresent() && existing.get().kind() == kind
                && Objects.equals(existing.get().title(), title) && Objects.equals(existing.get().body(), body)
                && Objects.equals(existing.get().actor(), actor)) {
            return existing.get();
        }
        return upsert(owner, key, kind, title, body, actor, linkType, linkId);
    }

    /** The thing this item is about no longer waits anyway: it leaves the list (kept, like a running task's). */
    private void hideIfOpen(String owner, String key) {
        store.findByKey(owner, key).filter(n -> n.state() == Notice.State.OPEN)
                .ifPresent(n -> save(n.with(Notice.Kind.TRACK, Notice.State.OPEN, n.title(), null, n.actor())));
    }

    private Notice save(Notice n) {
        store.save(n);
        return n;
    }

    private Notice require(String owner, String id) {
        return store.find(id).filter(n -> n.owner().equals(owner) && n.kind() != Notice.Kind.TRACK)
                .orElseThrow(() -> new NoticeNotFoundException(id));
    }

    private static void guard(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("to-do item not updated: {}", e.getMessage(), e);
        }
    }

    private static NoticeDto toDto(Notice n) {
        return new NoticeDto(n.id(), n.kind().name().toLowerCase(Locale.ROOT), n.state().name().toLowerCase(Locale.ROOT),
                n.title(), n.body(), n.actor(), n.linkType(), n.linkId(), n.createdAt(), n.updatedAt());
    }
}
