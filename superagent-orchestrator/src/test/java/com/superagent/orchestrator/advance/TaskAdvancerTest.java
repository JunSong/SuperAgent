package com.superagent.orchestrator.advance;

import com.superagent.agent.AgentService;
import com.superagent.agent.log.AgentLogService;
import com.superagent.agent.memory.AgentMemoryService;
import com.superagent.api.task.TaskCardDto;
import com.superagent.core.advancement.AdvanceAction;
import com.superagent.core.advancement.AdvancementRun;
import com.superagent.core.advancement.AdvancementStore;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItem;
import com.superagent.core.advancement.WorkItemType;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.proxyconfirm.ConfirmType;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.orchestrator.ProxyConfirmService;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import com.superagent.task.TaskService;
import com.superagent.task.TaskService.WaitingTask;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskAdvancerTest {

    /** Items and runs in memory; leases honoured like the real store's. */
    static class MemoryStore implements AdvancementStore {
        final Map<String, WorkItem> items = new HashMap<>();
        final Map<String, Instant> leases = new HashMap<>();
        final List<AdvancementRun> runs = new ArrayList<>();

        public Optional<WorkItem> find(WorkItemType type, String refId) {
            return Optional.ofNullable(items.get(refId));
        }

        public void save(WorkItem item) {
            items.put(item.refId(), item);
        }

        public boolean claim(WorkItemType type, String refId, Instant now, Instant until) {
            Instant held = leases.get(refId);
            if (!items.containsKey(refId) || held != null && held.isAfter(now)) {
                return false;
            }
            leases.put(refId, until);
            return true;
        }

        public void release(WorkItemType type, String refId) {
            leases.remove(refId);
        }

        public void log(AdvancementRun run) {
            runs.add(run);
        }

        public List<AdvancementRun> runs(String owner, int limit) {
            return runs;
        }

        public int actedSince(String owner, Instant since) {
            return (int) runs.stream().filter(r -> r.action() == AdvanceAction.ANSWER || r.action() == AdvanceAction.APPROVE
                    || r.action() == AdvanceAction.RETRY_STRONGER).count();
        }

        List<AdvanceAction> actions() {
            return runs.stream().map(AdvancementRun::action).toList();
        }
    }

    private final TaskService tasks = mock(TaskService.class);
    private final ProxyConfirmService rules = mock(ProxyConfirmService.class);
    private final ModelCall call = mock(ModelCall.class);
    private final MemoryStore store = new MemoryStore();
    private final Instant now = Instant.parse("2026-12-03T10:00:00Z");

    private TaskAdvancer advancer(int maxPerDay) {
        SettingsService settings = mock(SettingsService.class);
        when(settings.agentDefaultModel()).thenReturn("m");
        TaskAgentStore taskAgents = mock(TaskAgentStore.class);
        when(taskAgents.agentOf(any())).thenReturn(Optional.empty());
        AgentService agents = mock(AgentService.class);
        when(agents.findSuperAgent(any())).thenReturn(Optional.empty());
        when(rules.allows(any(), any(), any())).thenReturn(true);
        return new TaskAdvancer(tasks, store, rules, call, settings, taskAgents, mock(AgentStore.class),
                mock(AgentMemoryService.class), agents, mock(AgentLogService.class), mock(NoticeStore.class),
                6, maxPerDay, 5);
    }

    private static WaitingTask waiting(String id, WaitKind kind, String questionId, String retryReply) {
        Task t = new Task(id, "Write the report", "Summarise Q3 sales as a one-page PDF", TaskSource.WEB_CHAT, null, null,
                "general", TaskStatus.NEEDS_CONFIRMATION, 50, BigDecimal.ZERO, "m", null, "/ws/" + id, "ada", null,
                Instant.EPOCH, Instant.EPOCH, null, Instant.EPOCH);
        return new WaitingTask(t, null, new TaskCardDto.Question(questionId, "PDF or Word?", Instant.EPOCH), kind, retryReply, "执行");
    }

    private void modelSays(String answer) {
        when(call.ask(anyString(), anyString(), anyLong(), any())).thenReturn(answer);
    }

    @Test
    void answersFromTheMaterialsOnceAndHandsTheSameQuestionBackIfItComesAgain() {
        TaskAdvancer a = advancer(50);
        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.QUESTION, "q1", null)));
        modelSays("DECISION: ANSWER\nREASON: the brief says PDF\nANSWER:\nPDF, one page.");

        a.tick(now);
        verify(tasks).answerFor(eq("t1"), eq("ada"), eq("q1"), eq("PDF, one page."), contains("the brief says PDF"));
        verify(rules).record(eq("ada"), any(), eq(ConfirmType.TASK_ANSWER), eq("task"), eq("t1"), anyString());
        assertThat(store.items.get("t1").state()).isEqualTo(WorkItem.HANDLED);

        a.tick(now.plusSeconds(60)); // still asking q1 after the answer: the person's turn, not another guess
        verify(tasks).answerFor(any(), any(), any(), any(), any());
        assertThat(store.actions()).containsExactly(AdvanceAction.ANSWER, AdvanceAction.ESCALATE);

        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.CONFIRM_PLAN, "q2", null)));
        modelSays("DECISION: APPROVE\nREASON: covers the brief");
        a.tick(now.plusSeconds(120)); // a new question on the same task is looked at afresh
        verify(tasks).answerFor(eq("t1"), eq("ada"), eq("q2"), eq(AdvancePrompts.APPROVE), anyString());
    }

    @Test
    void whatTheModelWontAnswerAndWhatOnlyThePersonCanFixAreLeftToThem() {
        TaskAdvancer a = advancer(50);
        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.QUESTION, "q1", null),
                waiting("t2", WaitKind.BLOCKED, "q1", null)));
        modelSays("DECISION: ESCALATE\nREASON: needs her login");

        a.tick(now);
        verify(tasks, never()).answerFor(any(), any(), any(), any(), any());
        assertThat(store.items.get("t1").state()).isEqualTo(WorkItem.ESCALATED);
        assertThat(store.items.get("t1").lastReason()).contains("needs her login");
        assertThat(store.items.get("t2").state()).isEqualTo(WorkItem.ESCALATED);

        a.tick(now.plus(TaskAdvancer.REMIND_AFTER).plusSeconds(1)); // reminded once, not again
        a.tick(now.plus(TaskAdvancer.REMIND_AFTER).plusSeconds(60));
        assertThat(store.actions().stream().filter(x -> x == AdvanceAction.REMIND).count()).isEqualTo(2); // one per task
    }

    @Test
    void aCheckThatRanOutGetsOneRoundOnAStrongerModelThenGoesToThePerson() {
        TaskAdvancer a = advancer(50);
        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.CHECK_EXHAUSTED, "q1", "继续")));
        when(tasks.retryStronger(eq("t1"), eq("ada"), eq("q1"), eq("继续"), anyString())).thenReturn(true);

        a.tick(now);
        verify(rules).record(eq("ada"), any(), eq(ConfirmType.TASK_RETRY), eq("task"), eq("t1"), anyString());

        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.CHECK_EXHAUSTED, "q9", "继续")));
        a.tick(now.plusSeconds(600)); // ran out again after its stronger round
        verify(tasks).retryStronger(any(), any(), any(), any(), any());
        assertThat(store.actions()).containsExactly(AdvanceAction.RETRY_STRONGER, AdvanceAction.ESCALATE);

        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t2", WaitKind.REVIEW_STOPPED, "q1", "继续")));
        a.tick(now.plusSeconds(700)); // nothing stronger to move to
        assertThat(store.items.get("t2").state()).isEqualTo(WorkItem.ESCALATED);
    }

    @Test
    void itActsOnlyByThePersonsRuleAndWithinTheDailyLimit() {
        TaskAdvancer a = advancer(1);
        when(rules.allows(eq("ada"), any(), eq(ConfirmType.TASK_ANSWER))).thenReturn(false);
        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t1", WaitKind.QUESTION, "q1", null)));
        a.tick(now);
        verify(call, never()).ask(anyString(), anyString(), anyLong(), any());
        assertThat(store.items.get("t1").state()).isEqualTo(WorkItem.ESCALATED);

        when(rules.allows(eq("ada"), any(), eq(ConfirmType.TASK_ANSWER))).thenReturn(true);
        modelSays("DECISION: ANSWER\nREASON: in the brief\nANSWER:\nPDF");
        when(tasks.waitingTasks()).thenReturn(List.of(waiting("t2", WaitKind.QUESTION, "q1", null),
                waiting("t3", WaitKind.QUESTION, "q1", null)));
        a.tick(now);
        verify(tasks).answerFor(eq("t2"), any(), any(), any(), any());
        verify(tasks, never()).answerFor(eq("t3"), any(), any(), any(), any()); // over the day's limit
        assertThat(store.items.get("t3").lastReason()).contains("上限");
    }

    @Test
    void aDecisionThatIsntClearlyWrittenIsNeverActedOn() {
        assertThat(AdvancePrompts.parse(WaitKind.QUESTION, "sure, PDF").choice()).isEqualTo(AdvancePrompts.Choice.ESCALATE);
        assertThat(AdvancePrompts.parse(WaitKind.QUESTION, "DECISION: ANSWER\nREASON: x\nANSWER:\n").choice())
                .isEqualTo(AdvancePrompts.Choice.ESCALATE);
        AdvancePrompts.Decision multi = AdvancePrompts.parse(WaitKind.QUESTION,
                "DECISION: ANSWER\nREASON: brief\nANSWER:\nline one\nDECISION: ESCALATE\nline three");
        assertThat(multi.choice()).isEqualTo(AdvancePrompts.Choice.ANSWER);
        assertThat(multi.text()).isEqualTo("line one\nDECISION: ESCALATE\nline three"); // the answer is taken whole
        assertThat(AdvancePrompts.parse(WaitKind.QUESTION, "DECISION: APPROVE\nREASON: r").text())
                .isEqualTo(AdvancePrompts.TAKE_RECOMMENDATION);
    }
}
