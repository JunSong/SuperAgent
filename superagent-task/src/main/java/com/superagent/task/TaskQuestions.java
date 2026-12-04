package com.superagent.task;

import com.superagent.api.task.TaskCardDto;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.plugin.api.HarnessState;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

/** What a task waits for its owner to answer, with an id that changes whenever what is asked does. */
final class TaskQuestions {

    private TaskQuestions() {
    }

    /** {@code givenUp}: a failed task that won't be retried, which waits for its owner to say go on. Null: no question. */
    static TaskCardDto.Question of(Task t, HarnessState state, Supplier<List<ChatMessage>> messages, boolean givenUp) {
        if (t.status() == TaskStatus.ERROR && givenUp) {
            String why = t.error() == null || t.error().isBlank() ? "任务失败了" : t.error();
            // Retried with the same words once already: the same words a second time won't go further.
            boolean repeated = state != null && state.steps.stream()
                    .anyMatch(s -> s.status == HarnessState.Status.FAILED && s.failedRetries >= 1);
            String next = repeated
                    ? "👉 下一步：说明你改了什么（或要改什么）再回；同样的回复不会再跑一遍"
                    : "👉 下一步：回复「继续」";
            return new TaskCardDto.Question("error-" + hash(why + t.updatedAt()), why + "\n\n" + next, t.updatedAt());
        }
        if (t.status() != TaskStatus.NEEDS_CONFIRMATION) {
            return null;
        }
        HarnessState.Step step = state == null ? null : state.steps.stream().filter(s -> s.key.equals(state.waitingOn)).findFirst().orElse(null);
        if (step != null && step.note != null) {
            // The whole question counts, not only the part it quotes: a yes is to that very question.
            return new TaskCardDto.Question(hash(state.waitingOn + "\n" + step.note), step.note, t.updatedAt());
        }
        ChatMessage last = null;
        for (ChatMessage m : messages.get()) {
            if (m.role() == MessageRole.ASSISTANT && !m.content().isBlank()) {
                last = m;
            }
        }
        return last == null ? new TaskCardDto.Question("held-" + hash(t.id() + t.updatedAt()), "任务在等你同意后开始。\n\n👉 下一步：回复「确认」", null)
                : new TaskCardDto.Question(last.id(), last.content().replaceFirst("(?m)^[ \t]*NEEDS_CONFIRMATION[ \t]*[:：][ \t]*", ""),
                last.createdAt());
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
