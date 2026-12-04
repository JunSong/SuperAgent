package com.superagent.agent.chat;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatSession;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.chat.SessionStatus;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.task.TaskOrigin;
import com.superagent.core.task.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An agent's chat talks, its tasks do the work. A task an agent set off from its chat reports back there: when it
 * finishes, fails or needs the user's decision, a message goes into the agent's conversation, and the agent's
 * next turn is told (its CLI conversation never saw it). A task the SuperAgent hands a member does the same in the
 * member's chat (it took the task on, then how it went); the SuperAgent itself hears through its background.
 */
@Component
public class ChatTaskResults {

    /** Author of a task's report in the chat: this prefix plus the task id. */
    public static final String AUTHOR_PREFIX = "task:";

    /**
     * Work types are made and changed only in a chat (there is no editing page): the agent writes them for the user and
     * saves them once the user agreed.
     */
    static final String WORK_TYPE_RULES = """

            ## 工作类型
            工作类型是做某一类事的固定做法：有哪几步、每一步遵循什么规范、怎么算做完。它们只能在聊天里由你来写和改，用户不会自己写。
            - 和用户一起完成了一件以后还会再做的事，过程里用户提了不少要求和修改时，最后问一句「要不要把这次的做法存成一个工作类型？」。\
            用户同意后，先用 worktype_get 看一个内置的（如「写技术方案」）怎么写，再把这次走过的步骤和用户提过的要求整理成草稿，\
            用几句话加一张「步骤 / 做什么 / 怎么算做完」的表给用户看；用户确认后再用 worktype_save 保存，默认存成个人的。
            - 用户要改某个工作类型时，先用 worktype_get 读全文，改好后把改了哪里讲给用户听，用户确认后再保存。
            - 没有用户明确同意，不调用 worktype_save。

            ## 交给别的 Agent
            Agent 之间没有上下级。一件事明显更适合这个人的另一个 Agent（它的人设、技能正对口）时，用 agent_list 看他有哪些 Agent，            挑最合适的一个；按任务参数表列出要做的事，多加一行「交给：〈Agent 名称〉」，问「确认交给它吗？」，用户确认后再用 agent_handoff 交出去。            你自己做得好的事就自己做（create_task），不要为了交而交。

            """;

    /** Joins an agent's system prompt when it has the task tools; {@code kinds}: the special kinds the plugins bring. */
    static String guide(java.util.List<com.superagent.plugin.api.TaskKindPlugin> kinds) {
        return TaskConfirmPrompt.rules("create_task", "", kinds) + GUIDE_TAIL;
    }

    private static final String GUIDE_TAIL = ""
            + "任务由你自己执行（带着你的人设、记忆和技能）。完成、失败或需要确认时，结果会自动发到这个对话里（标着「任务通知」），用户可能接着它说。"
            + "任务在等确认（比如一份规格）而用户在对话里回了意见或确认时，用 send_task_message 把原话转给那个任务（任务 id 在通知里），然后简短告诉用户已转达。\n"
            + WORK_TYPE_RULES
            + MaterialPrompt.RULES;

    /** Put right before every user message, next to the request: the system prompt alone loses to the wording. */
    static final String TURN_CHECK = TaskConfirmPrompt.turnCheck("create_task") + MaterialPrompt.TURN_CHECK;

    private static final Logger log = LoggerFactory.getLogger(ChatTaskResults.class);
    private static final int RESULT_CHARS = 1500;

    private final ChatStore chats;
    private final AgentStore agents;
    private final TaskAgentStore taskAgents;
    private final TaskStore tasks;
    private final Set<String> proxyMessageKeys = ConcurrentHashMap.newKeySet();
    private org.springframework.beans.factory.ObjectProvider<TaskQuestionNotes> waits; // looked up per turn: it needs the tasks, which need the chats

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWaits(org.springframework.beans.factory.ObjectProvider<TaskQuestionNotes> waits) {
        this.waits = waits;
    }

    @org.springframework.beans.factory.annotation.Autowired
    ChatTaskResults(ChatStore chats, AgentStore agents, TaskAgentStore taskAgents, TaskStore tasks) {
        this.chats = chats;
        this.agents = agents;
        this.taskAgents = taskAgents;
        this.tasks = tasks;
    }

    ChatTaskResults(ChatStore chats, AgentStore agents, TaskAgentStore taskAgents) {
        this(chats, agents, taskAgents, null);
    }

    @EventListener
    public void onTaskStatus(NoticeEvents.TaskStatusChanged e) {
        if (e.retrying()) {
            log.info("task {} failed, will be retried: {}", e.taskId(), e.error());
            return; // told once, when the retries are used up
        }
        post(e.taskId(), e.status(), report(e));
    }

    @EventListener
    public void onTaskNote(NoticeEvents.TaskNote e) {
        post(e.taskId(), "note", "任务「" + e.title() + "」：" + e.text());
    }

    @EventListener
    public void onProxyConfirmed(NoticeEvents.ProxyConfirmed e) {
        if (!"task".equals(e.objectType()) || e.revoked()) {
            return;
        }
        post(e.objectId(), "proxy-confirmed", "SuperAgent 已代你确认：" + typeName(e.type()) + "（任务「"
                + taskTitle(e.objectId()) + "」）。理由：" + shortReason(e.reason()), proxyAuthor(e.recordId()));
    }

    @EventListener
    public void onProxyRefer(NoticeEvents.ProxyRefer e) {
        if (!"task".equals(e.objectType())) {
            return;
        }
        String reason = e.reason() == null || e.reason().isBlank()
                ? "按你的规则这项不代确认，等你处理" : shortReason(e.reason()) + "，等你处理";
        post(e.objectId(), "proxy-refer", "SuperAgent 没有代你确认：" + typeName(e.type()) + "（任务「"
                + taskTitle(e.objectId()) + "」）。原因：" + reason,
                proxyAuthor(e.type() + ":" + e.objectType() + ":" + e.objectId()));
    }

    private void post(String taskId, String status, String text) {
        post(taskId, status, text, AUTHOR_PREFIX + taskId);
    }

    private void post(String taskId, String status, String text, String author) {
        if (text == null) {
            return;
        }
        TaskOrigin origin = taskAgents.origin(taskId).filter(o -> o.sessionId() != null).orElse(null);
        // The chat it was set off from: usually the doer's own, but a task one agent handed to another reports to the first.
        String chatAgent = origin == null ? null : chats.findSession(origin.sessionId()).map(ChatSession::agentId)
                .filter(java.util.Objects::nonNull).orElse(origin.agentId());
        Agent agent = chatAgent == null ? null : agents.find(chatAgent).filter(a -> !a.isSuper()).orElse(null);
        if (agent == null) {
            return;
        }
        // Into the conversation the user sees now: the agent may have moved to a new session since.
        String sessionId = chats.listSessionsByAgent(agent.id()).stream()
                .filter(s -> s.status() != SessionStatus.DELETED)
                .max(Comparator.comparing(ChatSession::createdAt)).map(ChatSession::id).orElse(origin.sessionId());
        if (author.startsWith("proxy:") && !proxyMessageKeys.add(author)) {
            return;
        }
        chats.appendMessage(new ChatMessage(UUID.randomUUID().toString(), sessionId, MessageRole.ASSISTANT, text,
                Instant.now(), author));
        log.info("task {} ({}) reported back to agent {}'s chat", taskId, status, agent.id());
    }

    private static String proxyAuthor(String key) {
        return "proxy:" + key;
    }

    private static String shortReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "无";
        }
        return clip(reason.strip());
    }

    private static String typeName(String type) {
        return switch (type) {
            case "TASK_PARAMS" -> "任务参数";
            case "CODING_SPEC" -> "规格";
            case "TASK_ANSWER" -> "替你回答";
            case "TASK_RETRY" -> "换模型重试";
            case "WRITING_OUTLINE" -> "大纲";
            case "MERGE_LOCAL" -> "合并";
            default -> type;
        };
    }

    private String taskTitle(String taskId) {
        return tasks == null ? taskId : tasks.findTask(taskId).map(com.superagent.core.task.Task::title).orElse(taskId);
    }

    private static String report(NoticeEvents.TaskStatusChanged e) {
        String title = "「" + e.title() + "」";
        return switch (e.status()) {
            case "done" -> "任务" + title + "完成了。" + (e.result() == null || e.result().isBlank() ? ""
                    : "\n\n" + clip(e.result().strip()));
            case "error" -> "任务" + title + "失败了" + (e.error() == null || e.error().isBlank() ? "。" : "：" + clip(e.error().strip()));
            // Waiting on the user shows above the composer (the task's card), wherever the task was set off.
            default -> null; // pending, running, needs_confirmation, stopped (the user stopped it), deleted
        };
    }

    private static String clip(String s) {
        return s.length() <= RESULT_CHARS ? s : s.substring(0, RESULT_CHARS) + "…（完整结果见任务详情）";
    }

    /** The turn's prompt for an agent with the task tools: task reports since its last reply, then the check. */
    String prompt(String sessionId, String userPrompt, String agentId, String user) {
        StringBuilder sb = new StringBuilder();
        List<String> posts = postsSinceLastReply(sessionId);
        if (!posts.isEmpty()) {
            sb.append("## 你的任务刚才发到对话里的消息（接到的任务、完成的结果，按时间顺序）\n");
            posts.forEach(p -> sb.append("- ").append(p.replace("\n", "\n  ")).append("\n"));
            sb.append("\n");
        }
        if (waits != null) {
            waits.ifAvailable(w -> sb.append(w.ofAgent(agentId, user)));
        }
        return sb.append(TURN_CHECK).append("\n## 用户说\n").append(userPrompt).toString();
    }

    /** Task reports posted since the agent last answered (the newest user message itself is skipped), oldest first. */
    List<String> postsSinceLastReply(String sessionId) {
        List<ChatMessage> messages = chats.listMessages(sessionId);
        List<String> posts = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m.role() == MessageRole.USER) {
                continue;
            }
            if (m.role() != MessageRole.ASSISTANT || m.author() == null || !m.author().startsWith(AUTHOR_PREFIX)) {
                break;
            }
            posts.add(0, "（任务 " + m.author().substring(AUTHOR_PREFIX.length()) + "）" + m.content());
        }
        return posts;
    }
}
