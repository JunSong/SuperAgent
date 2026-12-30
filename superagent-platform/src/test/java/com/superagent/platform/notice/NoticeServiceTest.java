package com.superagent.platform.notice;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.automation.AutomationStore;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxTodoStore;
import com.superagent.core.notice.Notice;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.task.AssigneeType;
import com.superagent.core.task.HumanTaskState;
import com.superagent.core.task.MergeState;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class NoticeServiceTest {

    private static final class Store implements NoticeStore {
        final Map<String, Notice> rows = new LinkedHashMap<>();
        @Override public void save(Notice n) { rows.put(n.id(), n); }
        @Override public Optional<Notice> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<Notice> findByKey(String owner, String key) {
            return rows.values().stream().filter(n -> n.owner().equals(owner) && n.key().equals(key)).findFirst();
        }
        @Override public List<Notice> list(String owner, int limit) {
            return rows.values().stream().filter(n -> n.owner().equals(owner) && n.kind() != Notice.Kind.TRACK).toList();
        }
    }

    private final Store store = new Store();
    private final List<Object> published = new ArrayList<>();
    private final TaskStore tasks = Mockito.mock(TaskStore.class);
    private final NoticeService service;

    NoticeServiceTest() {
        AgentStore agents = Mockito.mock(AgentStore.class);
        Instant t = Instant.now();
        Mockito.when(agents.find("ag1")).thenReturn(Optional.of(new Agent("ag1", "写手", null, null, null, null,
                AgentStatus.ACTIVE, "ada", AgentKind.STANDARD, t, t)));
        service = new NoticeService(store, agents, Mockito.mock(AutomationStore.class), tasks,
                Mockito.mock(InboxTodoStore.class), Mockito.mock(EventSourceStore.class),
                Mockito.mock(SystemSettingStore.class), published::add, "Asia/Shanghai");
    }

    private void task(String status, String agentId) {
        service.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "写周报", "web_chat", status, null, agentId));
    }

    @Test
    void oneTaskIsOneItemThatMovesWithItsStatus() {
        task("pending", "ag1");
        assertThat(service.list("ada")).isEmpty(); // running work isn't shown
        task("needs_confirmation", null);
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.actor()).isEqualTo("写手"); // remembered from creation
        });
        task("running", null); // the user answered: no longer waiting on them
        assertThat(service.list("ada")).isEmpty();
        service.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "写周报", "web_chat", "done", null, null,
                "## 周报\n**本周**完成了登录改造。"));
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("done");
            assertThat(n.body()).isEqualTo("周报 本周完成了登录改造。"); // what came out, as plain text
            assertThat(n.state()).isEqualTo("open");
        });
        assertThat(service.markAllRead("ada", EnumSet.of(Notice.Kind.DONE, Notice.Kind.NOTICE))).isEqualTo(1);
        assertThat(service.list("ada")).singleElement().satisfies(n -> assertThat(n.state()).isEqualTo("done"));
        assertThat(service.list("bob")).isEmpty();
    }

    @Test
    void anItemIsAlsoHandedToTheNotificationModuleForExternalChannels() {
        List<NotificationMessage> messages = new ArrayList<>();
        service.setNotificationPublisher(messages::add);
        task("needs_confirmation", null);

        assertThat(messages).singleElement().satisfies(m -> {
            assertThat(m.source()).isEqualTo("notice");
            assertThat(m.recipient()).isEqualTo("ada");
            assertThat(m.inapp()).isFalse();
            assertThat(m.fingerprint()).contains("task:t1").contains("CONFIRM");
        });
    }

    @Test
    void plansCloseOnApprovalAndIgnoredTodosAreHandedBack() {
        service.onPlan(new NoticeEvents.PlanChanged("ada", "p1", "调研三家竞品", true));
        assertThat(service.list("ada")).singleElement().satisfies(n -> assertThat(n.kind()).isEqualTo("confirm"));
        service.onPlan(new NoticeEvents.PlanChanged("ada", "p1", null, false));
        assertThat(service.list("ada")).singleElement().satisfies(n -> assertThat(n.state()).isEqualTo("done"));

        service.onTodo(new NoticeEvents.InboxTodoChanged("td1", "ada", "回复老板", "支付超时", "王老板", "今天", "私聊",
                "open", null));
        String id = service.list("ada").stream().filter(n -> n.kind().equals("action")).findFirst().orElseThrow().id();
        service.ignore("ada", id);
        assertThat(published).singleElement().isEqualTo(new NoticeEvents.NoticeIgnored("ada", "todo", "td1"));
    }

    @Test
    void aDecisionAnsweredElsewhereLeavesTheList() {
        task("needs_confirmation", null);
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.status()).thenReturn(TaskStatus.NEEDS_CONFIRMATION);
        assertThat(service.list("ada")).singleElement().satisfies(n -> assertThat(n.kind()).isEqualTo("confirm"));

        Mockito.when(t1.status()).thenReturn(TaskStatus.RUNNING); // confirmed in its chat; the event never came
        assertThat(service.list("ada")).isEmpty();
        assertThat(service.stats("ada").toConfirm()).isZero();

        task("needs_confirmation", null);
        Mockito.when(t1.status()).thenReturn(TaskStatus.DONE);
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("done");
            assertThat(n.state()).isEqualTo("done");
        });
    }

    @Test
    void aProxyReferItemNamesTheTaskAndClearsWhenTheTaskMovesOn() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.status()).thenReturn(TaskStatus.NEEDS_CONFIRMATION);
        Mockito.when(t1.title()).thenReturn("开发需求 #2: 短信服务商扩展");
        // saved by an earlier version in the old wording: listed plainly, with the task title and the kind in words
        store.save(new Notice("n1", "ada", "proxyconfirm:refer:task:t1", Notice.Kind.CONFIRM, Notice.State.OPEN,
                "SuperAgent 没有代你确认：TASK_PARAMS", "参数表里还有 1 项待你确认（❓）", "SuperAgent", "task", "t1",
                Instant.now(), Instant.now()));

        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.title()).isEqualTo("「开发需求 #2: 短信服务商扩展」等你确认：任务参数");
            assertThat(n.body()).contains("SuperAgent 没有代你确认，原因：参数表里还有 1 项待你确认（❓）");
        });

        service.onTask(new NoticeEvents.TaskStatusChanged("t1", "ada", "开发需求 #2: 短信服务商扩展", "web_chat",
                "running", null, null));
        assertThat(service.list("ada")).as("the user confirmed: the item is gone").isEmpty();
    }

    @Test
    void aConfirmedItemNamesTheTaskInPlainWords() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.title()).thenReturn("写周报");
        service.onProxyConfirmed(new NoticeEvents.ProxyConfirmed("r1", "ada", "CODING_SPEC", "task", "t1",
                "规格齐全", false, false));

        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.title()).isEqualTo("SuperAgent 已代你确认：任务「写周报」的编码规格");
            assertThat(n.body()).contains("理由：规格齐全");
        });
    }

    @Test
    void aTaskHandedToSomeoneWaitsOnThemAndTheirAnswerGoesBackToWhoeverAsked() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.assigneeType()).thenReturn(AssigneeType.USER);
        Mockito.when(t1.assigneeUserId()).thenReturn("bob");
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ASSIGNED);

        human("t1", "bob", "assigned", null);
        assertThat(service.list("bob")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.title()).contains("对账");
            assertThat(n.linkType()).isEqualTo("task");
            assertThat(n.linkId()).isEqualTo("t1");
        });
        assertThat(service.list("ada")).isEmpty(); // nothing to tell whoever asked yet

        // He takes it: it no longer waits on him, and the asker still hears nothing.
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ACCEPTED);
        human("t1", "bob", "accepted", null);
        assertThat(service.list("bob")).isEmpty();
        assertThat(service.list("ada")).isEmpty();

        // Blocked, with what he needs: the asker hears it.
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.BLOCKED);
        human("t1", "bob", "blocked", "等财务开权限");
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.body()).contains("等财务开权限");
        });
        assertThat(service.list("bob")).isEmpty();
    }

    @Test
    void aTaskNotTakenInTimeRemindsThePersonAndTellsTheAsker() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.assigneeType()).thenReturn(AssigneeType.USER);
        Mockito.when(t1.assigneeUserId()).thenReturn("bob");
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ASSIGNED);

        service.onHumanTaskOverdue(new NoticeEvents.HumanTaskOverdue("t1", "ada", "对账", "bob", 26));
        assertThat(service.list("bob")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.title()).contains("对账", "26 小时");
        });
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.title()).contains("对账", "26 小时");
        });

        // Taken: the reminders go away.
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ACCEPTED);
        assertThat(service.list("bob")).isEmpty();
        assertThat(service.list("ada")).isEmpty();
    }

    @Test
    void aTaskNothingWaitsOnAnyMoreLeavesTheListEvenWithoutItsEvent() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.assigneeType()).thenReturn(AssigneeType.USER);
        Mockito.when(t1.assigneeUserId()).thenReturn("bob");
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ASSIGNED);
        human("t1", "bob", "assigned", null);
        assertThat(service.list("bob")).hasSize(1);

        // Reassigned to someone else while the server was down: the item no longer waits on bob.
        Mockito.when(t1.assigneeUserId()).thenReturn("eve");
        assertThat(service.list("bob")).isEmpty();
    }

    @Test
    void whatTheUserSettledIsNotReopenedByTheSameNews() {
        Task t1 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t1")).thenReturn(Optional.of(t1));
        Mockito.when(t1.assigneeType()).thenReturn(AssigneeType.USER);
        Mockito.when(t1.assigneeUserId()).thenReturn("bob");
        Mockito.when(t1.humanState()).thenReturn(HumanTaskState.ASSIGNED);
        human("t1", "bob", "assigned", null);
        String id = service.list("bob").get(0).id();
        service.markDone("bob", id);

        human("t1", "bob", "assigned", null); // the same task, still waiting: nothing new to say
        assertThat(service.list("bob")).singleElement().satisfies(n -> assertThat(n.state()).isEqualTo("done"));
    }

    @Test
    void aDeliveryWaitingForItsMergeIsOneItemUntilItMoves() {
        Task t2 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t2")).thenReturn(Optional.of(t2));
        Mockito.when(t2.status()).thenReturn(TaskStatus.NEEDS_CONFIRMATION); // a delivery stops for its merge
        Mockito.when(t2.mergeState()).thenReturn(MergeState.PENDING);
        service.onMergeWaiting(new NoticeEvents.TaskMergeWaiting("t2", "ada", "登录限制", "dev-14"));
        assertThat(service.list("ada")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.title()).contains("等你合并");
            assertThat(n.body()).contains("dev-14");
        });

        service.onMergeOverdue(new NoticeEvents.TaskMergeOverdue("t2", "ada", "登录限制", "dev-14", 26));
        assertThat(service.list("ada")).singleElement().satisfies(n -> assertThat(n.title()).contains("26 小时"));

        Mockito.when(t2.mergeState()).thenReturn(MergeState.MERGED); // merged in the task page; the event never came
        assertThat(service.list("ada")).isEmpty();
    }

    @Test
    void aMergeWaitingPastTheLimitRemindsTheProjectOwnerAndItsReviewers() {
        Task t2 = Mockito.mock(Task.class);
        Mockito.when(tasks.findTask("t2")).thenReturn(Optional.of(t2));
        Mockito.when(t2.status()).thenReturn(TaskStatus.NEEDS_CONFIRMATION);
        Mockito.when(t2.mergeState()).thenReturn(MergeState.PENDING);
        ProjectAccess projects = Mockito.mock(ProjectAccess.class);
        Mockito.when(projects.projectOfTask("t2")).thenReturn(Optional.of("p1"));
        Mockito.when(projects.ownerOf("p1")).thenReturn("carol");
        Mockito.when(projects.reviewersOf("p1")).thenReturn(List.of("bob", "dave"));
        service.setProjects(projects);

        service.onMergeWaiting(new NoticeEvents.TaskMergeWaiting("t2", "ada", "登录限制", "dev-14"));
        assertThat(service.list("ada")).isEmpty(); // the owner and reviewers can merge it
        assertThat(service.list("bob")).singleElement().satisfies(n -> assertThat(n.title()).contains("等你合并"));
        assertThat(service.list("carol")).singleElement().satisfies(n -> assertThat(n.title()).contains("等你合并"));
        assertThat(service.list("dave")).singleElement().satisfies(n -> assertThat(n.title()).contains("等你合并"));

        service.onMergeOverdue(new NoticeEvents.TaskMergeOverdue("t2", "ada", "登录限制", "dev-14", 26));
        assertThat(service.list("ada")).isEmpty();
        assertThat(service.list("bob")).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("confirm");
            assertThat(n.title()).contains("登录限制", "26 小时");
            assertThat(n.body()).contains("dev-14");
        });
        assertThat(service.list("dave")).singleElement().satisfies(n -> assertThat(n.title()).contains("26 小时"));
        assertThat(service.list("carol")).singleElement().satisfies(n -> {
            assertThat(n.title()).contains("登录限制", "26 小时");
            assertThat(n.body()).contains("项目负责人");
        });

        Mockito.when(t2.mergeState()).thenReturn(MergeState.MERGED);
        assertThat(service.list("bob")).isEmpty();
        assertThat(service.list("carol")).isEmpty();
        assertThat(service.list("dave")).isEmpty();
    }

    private void human(String taskId, String assignee, String state, String reason) {
        service.onHumanTask(new NoticeEvents.HumanTaskChanged(taskId, "ada", "对账", assignee, state, reason));
    }
}
