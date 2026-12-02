package com.superagent.orchestrator;

import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.MessageRole;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SuperAgentInboxTest {

    private static final Instant T0 = Instant.parse("2026-11-04T10:00:00Z");
    private static final Duration QUIET = Duration.ofSeconds(10);
    private static final Duration MAX_WAIT = Duration.ofSeconds(60);

    private static ChatMessage msg(MessageRole role, int secondsAfterT0) {
        return new ChatMessage("m" + secondsAfterT0, "s", role, "x", T0.plusSeconds(secondsAfterT0));
    }

    @Test
    void onlyInputAfterTheCursorIsPendingAndTheAgentsOwnRepliesNeverAre() {
        List<ChatMessage> all = List.of(msg(MessageRole.USER, 0), msg(MessageRole.ASSISTANT, 5),
                msg(MessageRole.USER, 20), msg(MessageRole.SYSTEM, 25), msg(MessageRole.ASSISTANT, 30));

        assertThat(SuperAgentInbox.pending(all, T0.plusSeconds(5))).extracting(ChatMessage::id)
                .containsExactly("m20", "m25"); // a task report (system) counts as input too
        assertThat(SuperAgentInbox.pending(all, null)).hasSize(3);
    }

    @Test
    void aRoundWaitsForQuietButNeverLongerThanMaxWait() {
        List<ChatMessage> burst = List.of(msg(MessageRole.USER, 0), msg(MessageRole.USER, 4));

        assertThat(SuperAgentInbox.due(burst, T0.plusSeconds(8), QUIET, MAX_WAIT, false)).isFalse(); // still typing
        assertThat(SuperAgentInbox.due(burst, T0.plusSeconds(14), QUIET, MAX_WAIT, false)).isTrue();  // 10s quiet
        assertThat(SuperAgentInbox.due(burst, T0.plusSeconds(1), QUIET, MAX_WAIT, true)).isTrue();    // plan approved

        // Someone who keeps sending every few seconds still gets a round once the oldest has waited max-wait.
        List<ChatMessage> stream = List.of(msg(MessageRole.USER, 0), msg(MessageRole.USER, 58));
        assertThat(SuperAgentInbox.due(stream, T0.plusSeconds(60), QUIET, MAX_WAIT, false)).isTrue();
        assertThat(SuperAgentInbox.due(List.of(), T0.plusSeconds(600), QUIET, MAX_WAIT, true)).isFalse();
    }

    @Test
    void anAssignedTaskThatMovesOnIsFollowedAndItsEndIsTold() {
        assertThat(SuperAgentInbox.workStatus("pending")).isEqualTo("running");
        assertThat(SuperAgentInbox.workStatus("needs_confirmation")).isEqualTo("needs_confirmation");
        assertThat(SuperAgentInbox.workStatus("error")).isEqualTo("error");
        assertThat(SuperAgentInbox.ended("登录", "开发", "done", "已合并")).contains("登录", "完成", "已合并");
        assertThat(SuperAgentInbox.ended("登录", "开发", "error", "boom")).contains("失败", "boom");
        assertThat(SuperAgentInbox.ended("登录", "开发", "needs_confirmation", "规格")).isNull(); // the card asks
        assertThat(SuperAgentInbox.ended("登录", "开发", "stopped", null)).isNull();
    }
}
