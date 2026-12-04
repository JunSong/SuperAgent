package com.superagent.orchestrator.advance;

import com.superagent.agent.AgentService;
import com.superagent.agent.log.AgentLogService;
import com.superagent.agent.memory.AgentMemoryService;
import com.superagent.core.advancement.AdvanceAction;
import com.superagent.core.advancement.AdvancementRun;
import com.superagent.core.advancement.AdvancementStore;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItem;
import com.superagent.core.advancement.WorkItemType;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.notice.Notice;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.proxyconfirm.ConfirmType;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.usage.UsageContext;
import com.superagent.orchestrator.ProxyConfirmService;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import com.superagent.task.TaskQuestionChangedException;
import com.superagent.task.TaskService;
import com.superagent.task.TaskService.WaitingTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Each person's SuperAgent moving their tasks on while they are away: a task that stopped to ask something or to have a
 * plan agreed is answered from its materials; a check or review that ran out of rounds gets one more on a stronger
 * model; everything else, and anything it is unsure of, is left to the person with the reason on their to-do item.
 * It acts only by the person's "confirm for me" rule (on by default), records each step there, and keeps to limits per
 * task and per day so it can never run away.
 */
@Service
public class TaskAdvancer {

    private static final Logger log = LoggerFactory.getLogger(TaskAdvancer.class);

    static final Duration LEASE = Duration.ofMinutes(5);
    static final Duration REMIND_AFTER = Duration.ofHours(4);
    static final int RECENT_MESSAGES = 6;
    static final long ASK_SECONDS = 180;

    private final TaskService tasks;
    private final AdvancementStore store;
    private final ProxyConfirmService rules;
    private final ModelCall call;
    private final SettingsService settings;
    private final TaskAgentStore taskAgents;
    private final AgentStore agentStore;
    private final AgentMemoryService memory;
    private final AgentService agents;
    private final AgentLogService runLog;
    private final NoticeStore notices;
    private final int maxStepsPerTask;
    private final int maxPerDay;
    private final int perTick;
    private ModelRouter router; // null in tests: the default model

    public TaskAdvancer(TaskService tasks, AdvancementStore store, ProxyConfirmService rules, ModelCall call,
                        SettingsService settings, TaskAgentStore taskAgents, AgentStore agentStore, AgentMemoryService memory,
                        AgentService agents, AgentLogService runLog, NoticeStore notices,
                        @Value("${superagent.advancement.max-steps-per-task:6}") int maxStepsPerTask,
                        @Value("${superagent.advancement.max-per-day:50}") int maxPerDay,
                        @Value("${superagent.advancement.per-tick:5}") int perTick) {
        this.tasks = tasks;
        this.store = store;
        this.rules = rules;
        this.call = call;
        this.settings = settings;
        this.taskAgents = taskAgents;
        this.agentStore = agentStore;
        this.memory = memory;
        this.agents = agents;
        this.runLog = runLog;
        this.notices = notices;
        this.maxStepsPerTask = maxStepsPerTask;
        this.maxPerDay = maxPerDay;
        this.perTick = perTick;
    }

    @Autowired(required = false)
    void setRouter(ModelRouter router) {
        this.router = router;
    }

    /** One pass over the current company's waiting tasks. */
    public void tick(Instant now) {
        int acted = 0;
        for (WaitingTask w : tasks.waitingTasks()) {
            if (acted >= perTick) {
                return; // the rest on the next pass
            }
            WorkItem item = track(w, now);
            if (item == null || !store.claim(WorkItemType.TASK, w.task().id(), now, now.plus(LEASE))) {
                continue;
            }
            try {
                if (advance(w, item, now)) {
                    acted++;
                }
            } catch (TaskQuestionChangedException e) {
                // The person (or the task) moved first: nothing to do about this question any more.
            } catch (RuntimeException e) {
                log.warn("advancing task {} failed", w.task().id(), e);
                escalate(w, item, "替你处理时出错：" + e.getMessage(), now);
            } finally {
                store.release(WorkItemType.TASK, w.task().id());
            }
        }
    }

    /** The item for this wait, saved; null when there is nothing to do now (already handled, or left to the person). */
    private WorkItem track(WaitingTask w, Instant now) {
        String id = w.task().id();
        WorkItem item = store.find(WorkItemType.TASK, id).orElse(null);
        if (item == null) {
            item = WorkItem.open(WorkItemType.TASK, id, w.task().createdBy(), w.projectId(), w.kind(), w.question().id(), now);
            store.save(item);
            return item;
        }
        if (!w.question().id().equals(item.questionId())) {
            item = item.asking(w.kind(), w.question().id(), now);
            store.save(item);
            return item;
        }
        if (WorkItem.HANDLED.equals(item.state())) {
            // It was answered (or sent round again), yet waits on the very same question: the person's turn.
            escalate(w, item, "替你回答过一次，任务还是停在同一个问题上", now);
            return null;
        }
        if (WorkItem.ESCALATED.equals(item.state()) && item.remindAt() != null && !item.reminded()
                && !now.isBefore(item.remindAt())) {
            remind(w, item, now);
        }
        return WorkItem.OPEN.equals(item.state()) ? item : null;
    }

    /** True when it acted on the task (answered or sent it round again). */
    private boolean advance(WaitingTask w, WorkItem item, Instant now) {
        String owner = w.task().createdBy();
        ConfirmType type = w.kind().answerable() ? ConfirmType.TASK_ANSWER : w.kind().retryable() ? ConfirmType.TASK_RETRY : null;
        if (type == null) {
            escalate(w, item, w.kind() == WaitKind.FAILED ? "任务失败了，要你决定怎么办" : "这一步要你本人处理（权限、路径、环境或合并）", now);
            return false;
        }
        if (!rules.allows(owner, w.projectId(), type)) {
            store.save(item.escalated("你没有开启「代我确认」里的这一项", null, now)); // their choice: no reason on the item
            return false;
        }
        if (item.autoSteps() >= maxStepsPerTask) {
            escalate(w, item, "这个任务已经替你处理了 " + item.autoSteps() + " 次，剩下的交给你", now);
            return false;
        }
        if (store.actedSince(owner, now.minus(Duration.ofDays(1))) >= maxPerDay) {
            escalate(w, item, "今天已经替你处理了 " + maxPerDay + " 次，到了每天的上限", now);
            return false;
        }
        return w.kind().answerable() ? answer(w, item, now) : retry(w, item, now);
    }

    private boolean answer(WaitingTask w, WorkItem item, Instant now) {
        String owner = w.task().createdBy();
        String agentId = taskAgents.agentOf(w.task().id()).orElse(null);
        String agentMemory = agentId == null ? null : agentStore.find(agentId).map(memory::read).orElse(null);
        AdvancePrompts.Materials m = new AdvancePrompts.Materials(owner, w.task().title(), w.task().brief(),
                tasks.requirementText(w.task().id()), agentMemory, w.step(),
                tasks.recentMessages(w.task().id(), RECENT_MESSAGES), w.question().text());
        String reply = call.ask(model(), AdvancePrompts.prompt(w.kind(), m), ASK_SECONDS,
                new UsageContext(owner, UsageContext.SOURCE_SUPERAGENT, agentId, w.task().id(), null, null));
        AdvancePrompts.Decision d = AdvancePrompts.parse(w.kind(), reply);
        if (d.choice() == AdvancePrompts.Choice.ESCALATE) {
            escalate(w, item, "没有替你回答：" + d.reason(), now);
            return false;
        }
        AdvanceAction action = d.choice() == AdvancePrompts.Choice.APPROVE ? AdvanceAction.APPROVE : AdvanceAction.ANSWER;
        String said = action == AdvanceAction.APPROVE && w.kind() == WaitKind.CONFIRM_PLAN ? "确认了方案" : "回答了：" + firstLine(d.text());
        tasks.answerFor(w.task().id(), owner, w.question().id(), d.text(),
                "SuperAgent 按你的「代我确认」规则替你" + said + "（依据：" + d.reason() + "）");
        rules.record(owner, w.projectId(), ConfirmType.TASK_ANSWER, "task", w.task().id(), said + "。依据：" + d.reason());
        done(w, item, action, d.reason(), d.text(), now);
        return true;
    }

    private boolean retry(WaitingTask w, WorkItem item, Instant now) {
        if (item.retried()) {
            escalate(w, item, "已经换更强的模型多做了一轮，还是没通过", now);
            return false;
        }
        String what = w.kind() == WaitKind.REVIEW_STOPPED ? "审查停了下来" : "检查的轮数用完了";
        if (w.retryReply() == null || !tasks.retryStronger(w.task().id(), w.task().createdBy(), w.question().id(),
                w.retryReply(), "SuperAgent：" + what + "，按你的「代我确认」规则")) {
            escalate(w, item, what + "，但没有更强的模型可换（模型是指定的、已经是最强的，或没有开启按难度选模型）", now);
            return false;
        }
        String reason = what + "，换更强的模型再做一轮";
        rules.record(w.task().createdBy(), w.projectId(), ConfirmType.TASK_RETRY, "task", w.task().id(), reason);
        done(w, item, AdvanceAction.RETRY_STRONGER, reason, w.retryReply(), now);
        return true;
    }

    private void done(WaitingTask w, WorkItem item, AdvanceAction action, String reason, String detail, Instant now) {
        store.save(item.acted(action, reason, now));
        record(w, action, reason, detail, now);
    }

    /** Left to the person: the reason goes on their to-do item for this task, and they are reminded once later. */
    private void escalate(WaitingTask w, WorkItem item, String reason, Instant now) {
        store.save(item.escalated(reason, now.plus(REMIND_AFTER), now));
        record(w, AdvanceAction.ESCALATE, reason, null, now);
        annotate(w, "SuperAgent 没有替你处理：" + reason);
    }

    private void remind(WaitingTask w, WorkItem item, Instant now) {
        store.save(item.remindedNow(now));
        record(w, AdvanceAction.REMIND, "任务还在等你", null, now);
        annotate(w, "提醒：这个任务已经等你 " + Duration.between(item.updatedAt(), now).toHours() + " 小时以上了。"
                + (item.lastReason() == null ? "" : "SuperAgent 没有替你处理：" + item.lastReason()));
    }

    /** The task's own to-do item (one per task) says why it still waits; touched, it moves up the list. */
    private void annotate(WaitingTask w, String line) {
        String owner = w.task().createdBy();
        notices.findByKey(owner, "task:" + w.task().id())
                .filter(n -> n.kind() == Notice.Kind.CONFIRM && n.state() == Notice.State.OPEN)
                .ifPresent(n -> notices.save(n.with(Notice.Kind.CONFIRM, Notice.State.OPEN, n.title(),
                        "等待你确认后继续\n" + line, n.actor())));
    }

    private void record(WaitingTask w, AdvanceAction action, String reason, String detail, Instant now) {
        String owner = w.task().createdBy();
        store.log(new AdvancementRun(UUID.randomUUID().toString(), WorkItemType.TASK, w.task().id(), owner, w.kind(),
                action, reason, detail, now));
        agents.findSuperAgent(owner).ifPresent(sa -> runLog.info(sa, AgentLogService.SUPERAGENT,
                "推进任务「" + w.task().title() + "」：" + label(action), reason + (detail == null ? "" : "\n\n" + detail)));
    }

    private static String label(AdvanceAction a) {
        return switch (a) {
            case ANSWER -> "代答";
            case APPROVE -> "代确认";
            case RETRY_STRONGER -> "换更强的模型再做一轮";
            case REMIND -> "提醒";
            case ESCALATE -> "交给本人";
            default -> a.name();
        };
    }

    private String model() {
        List<String> models = router == null ? List.of() : router.chatModels();
        return models.isEmpty() ? settings.agentDefaultModel() : models.get(0);
    }

    private static String firstLine(String s) {
        String l = s.strip().lines().findFirst().orElse("");
        return l.length() <= 80 ? l : l.substring(0, 80) + "…";
    }
}
