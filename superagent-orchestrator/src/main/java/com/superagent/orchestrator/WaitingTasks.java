package com.superagent.orchestrator;

import com.superagent.agent.chat.TaskQuestionNotes;
import com.superagent.api.task.TaskCardDto;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.task.TaskService;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;

/** Tells a chat's model which of the user's tasks wait for them, so it knows what their words may be an answer to. */
@Component
class WaitingTasks implements TaskQuestionNotes {

    private static final int RECENT = 100;
    private static final int QUESTION_CHARS = 1500;

    private final TaskService tasks;
    private final TaskAgentStore taskAgents;

    WaitingTasks(TaskService tasks, TaskAgentStore taskAgents) {
        this.tasks = tasks;
        this.taskAgents = taskAgents;
    }

    @Override
    public String ofAgent(String agentId, String user) {
        return section(taskAgents.tasksForAgent(agentId), user);
    }

    String section(Collection<String> taskIds, String user) {
        List<TaskCardDto> waiting = tasks.cards(taskIds.stream().limit(RECENT).toList(), user).stream()
                .filter(c -> c.mine() && c.question() != null).toList();
        if (waiting.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("## 正在等用户回复的任务（用户在输入框上方能看到）\n");
        for (TaskCardDto c : waiting) {
            String text = c.question().text().strip();
            sb.append("- ").append(c.id()).append(" | ").append(c.title()).append(c.step() == null ? "" : " | 停在：" + c.step())
                    .append("\n  ").append((text.length() <= QUESTION_CHARS ? text : text.substring(0, QUESTION_CHARS) + "…")
                            .replace("\n", "\n  ")).append("\n");
        }
        return sb.append(TaskQuestionNotes.RULE).append("\n\n").toString();
    }
}
