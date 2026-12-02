package com.superagent.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.task.TaskCardDto;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.plugin.api.HarnessState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What a chat passes on to a task is what its user said, to the question they saw: nothing the model made up. */
class TaskReplyMcpToolsTest {

    private static final Instant ASKED = Instant.parse("2026-11-30T08:00:00Z");
    private final TaskService tasks = mock(TaskService.class);
    private final ChatStore chats = mock(ChatStore.class);
    private final TaskReplyMcpTools tool = new TaskReplyMcpTools(tasks, chats);

    private void said(String text, String author, Instant at) {
        when(tasks.askedOf("t1", "ada")).thenReturn(new TaskCardDto.Question("q1", "规格，请确认", ASKED));
        when(chats.listMessages("s")).thenReturn(List.of(new ChatMessage("m", "s", MessageRole.USER, text, at, author)));
    }

    private void reply(String session, String quote) {
        var args = new ObjectMapper().createObjectNode().put("task_id", "t1");
        if (quote != null) {
            args.put("quote", quote);
        }
        tool.call(new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", session, "r", null), "task_reply", args);
    }

    private UserWords passedOn() {
        ArgumentCaptor<UserWords> words = ArgumentCaptor.forClass(UserWords.class);
        verify(tasks).replyInWords(eq("t1"), eq("ada"), eq("q1"), words.capture(), any());
        return words.getValue();
    }

    @Test
    void theUsersWholeMessageReachesTheTask() {
        said("只放开删除，仓库限制保留", "ada", ASKED.plusSeconds(5));
        reply("s", null);
        assertThat(passedOn().text()).isEqualTo("只放开删除，仓库限制保留");
    }

    @Test
    void wordsTheUserDidNotSayAreRefused() {
        said("我不确认，先看看", "ada", ASKED.plusSeconds(5));
        for (String made : List.of("确认", "先看看", "同意，开始吧")) {
            assertThatThrownBy(() -> reply("s", made)).isInstanceOf(McpToolException.class).hasMessageContaining("整句");
        }
        verify(tasks, never()).replyInWords(any(), any(), any(), any(), any());
    }

    @Test
    void backgroundRoundsSomeoneElsesWordsAndAnEarlierQuestionAreRefused() {
        said("确认", "ada", ASKED.plusSeconds(5));
        assertThatThrownBy(() -> reply(null, null)).hasMessageContaining("后台");
        said("确认", "bob", ASKED.plusSeconds(5));
        assertThatThrownBy(() -> reply("s", null)).hasMessageContaining("没有找到");
        said("确认", "ada", ASKED.minusSeconds(5));
        assertThatThrownBy(() -> reply("s", null)).hasMessageContaining("更新").hasMessageContaining("规格，请确认");
        verify(tasks, never()).replyInWords(any(), any(), any(), any(), any());
    }

    @Test
    void oneMessageMayAnswerSeveralTasksSentenceBySentence() {
        assertThat(UserWords.of("第一个确认，第二个改成只读", "第一个确认").text()).isEqualTo("第一个确认");
        assertThat(UserWords.of("第一个确认，第二个改成只读", "第二个改成只读").text()).isEqualTo("第二个改成只读");
        assertThatThrownBy(() -> UserWords.of("如果过了，第一个确认", "第一个确认")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UserWords.of("他说可以，开始开发", "开始开发")).isInstanceOf(IllegalArgumentException.class);
        assertThat(UserWords.of("确认。不对，先别。", "确认").rest()).containsExactly("不对，先别。");
        assertThat(UserWords.of("确认？再说", "确认").text()).isEqualTo("确认？"); // as said, its question mark too
    }

    @Test
    void aNoteNeverStandsForTheUserNorDoesAYesTheRestTakesBack() {
        TaskService service = serviceWaitingAt("spec");
        assertThatThrownBy(() -> service.replyInWords("t1", "ada", null, UserWords.of("确认。不对，先别。", "确认"), null))
                .isInstanceOf(IllegalArgumentException.class);
        service.replyInWords("t1", "ada", null, new UserWords("选 2", List.of()), "2 是只放开删除");
        verify(service).reply(eq("t1"), eq("ada"), any(), org.mockito.ArgumentMatchers.startsWith("选 2\n"), any(), any());
        service.replyInWords("t1", "ada", null, new UserWords("确认", List.of()), "第 3 条去掉");
        verify(service).reply("t1", "ada", null, "确认", List.of(), List.of());

        TaskService delivering = serviceWaitingAt("deliver");
        delivering.replyInWords("t1", "ada", null, new UserWords("我看看", List.of()), "用户同意，继续合并");
        verify(delivering).reply("t1", "ada", null, "我看看", List.of(), List.of());
    }

    @Test
    void aModelsOwnMessageNeverAnswersACodingTask() {
        TaskService service = serviceWaitingAt("spec");
        assertThatThrownBy(() -> service.messageFromAgent("t1", "ada", "确认")).hasMessageContaining("task_reply");
    }

    /** A real service over mocks, with the task's coding flow stopped at {@code step}; only the reply itself is stubbed. */
    private static TaskService serviceWaitingAt(String step) {
        HarnessState state = new HarnessState();
        state.waitingOn = step;
        var phases = mock(com.superagent.core.task.TaskPhaseStore.class);
        when(phases.findPhasesJson("t1")).thenReturn(java.util.Optional.of(state.toJson()));
        var store = mock(com.superagent.core.task.TaskStore.class);
        Task t = mock(Task.class);
        when(t.createdBy()).thenReturn("ada");
        when(t.status()).thenReturn(TaskStatus.NEEDS_CONFIRMATION);
        when(t.flow()).thenReturn("coding");
        when(store.findTask("t1")).thenReturn(java.util.Optional.of(t));
        TaskService service = org.mockito.Mockito.spy(new TaskService(store, phases, null, mock(ChatStore.class), List.of(), null,
                System.getProperty("java.io.tmpdir") + "/sa-test-" + java.util.UUID.randomUUID(), "", "", false, 1, "ada",
                null, null, null, null, null));
        // The flow's own reading of a reply comes through the harness the task kind brings.
        service.setHarnesses(List.of(new com.superagent.plugin.api.TaskHarness() {
            @Override public String kind() { return "coding"; }
            @Override public HarnessState start(Task task, String delivery) { return new HarnessState(); }
            @Override public void drive(com.superagent.plugin.api.HarnessRun run) { }
            @Override public boolean approvesReply(String reply) {
                return reply.startsWith("确认") || reply.startsWith("继续");
            }
            @Override public boolean takesUserNote(String waitingOn) {
                return List.of("spec", "develop", "verify", "review", "accept").contains(waitingOn);
            }
            @Override public boolean holdsRequirement(String reply) {
                return reply.contains("不对") || reply.contains("先别") || reply.contains("？");
            }
        }));
        org.mockito.Mockito.doNothing().when(service).reply(any(), any(), any(), any(), any(), any());
        return service;
    }
}
