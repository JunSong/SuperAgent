package com.superagent.event;

import com.superagent.api.inbox.InboxDigestDto;
import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxEventStore;
import com.superagent.core.inbox.InboxTodo;
import com.superagent.core.inbox.InboxTodoStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The daily overview a person reads once: what routine group messages came in (grouped by conversation), what high
 * priority messages were never handled, and what to-dos are still open. It summarizes; it never acts.
 */
@Service
public class InboxDigestService {

    private static final int RECENT = 2000;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final InboxEventStore events;
    private final InboxTodoStore todos;
    private final java.util.function.Supplier<Instant> clock;
    /** Names projects in the personal digest; null in tests, where the id stands in for the name. */
    private com.superagent.core.project.ProjectStore projects;
    /** Sends a reply the person typed in the digest; null in tests, where nothing is sent. Resolved lazily: the
     * outbox's senders depend on the inbox, which depends on this service. */
    private org.springframework.beans.factory.ObjectProvider<com.superagent.event.channel.ChannelOutboxService> outboxProvider;

    /** The clock-taking constructor is for tests, so name the one Spring builds. */
    @Autowired
    public InboxDigestService(InboxEventStore events, InboxTodoStore todos) {
        this(events, todos, Instant::now);
    }

    InboxDigestService(InboxEventStore events, InboxTodoStore todos, java.util.function.Supplier<Instant> clock) {
        this.events = events;
        this.todos = todos;
        this.clock = clock;
    }

    @Autowired(required = false)
    void setProjects(com.superagent.core.project.ProjectStore projects) {
        this.projects = projects;
    }

    @Autowired(required = false)
    void setOutbox(org.springframework.beans.factory.ObjectProvider<com.superagent.event.channel.ChannelOutboxService> outbox) {
        this.outboxProvider = outbox;
    }

    /** What a reply became: the queued message and its state. */
    public record Reply(String id, String status) {
    }

    /**
     * A reply the person typed in the digest, sent back into the conversation the message came from, as that person.
     * It is a passive reply (they started it), so it does not wait for approval — but their own channel account must
     * be authorized, and the message must be theirs and from a channel that can carry a reply.
     */
    public Reply reply(String owner, String eventId, String text) {
        InboxEvent e = events.findEvent(eventId)
                .filter(x -> owner != null && owner.equals(x.owner()))
                .orElseThrow(() -> new com.superagent.core.error.NotFoundException("没有这条消息"));
        String body = text == null ? "" : text.strip();
        if (body.isEmpty() || body.length() > 1000) {
            throw new IllegalArgumentException("回复内容要在 1 到 1000 字之间");
        }
        List<String> reachable = List.of(com.superagent.core.inbox.EventSource.FEISHU,
                com.superagent.core.inbox.EventSource.DINGTALK, com.superagent.core.inbox.EventSource.WECOM,
                com.superagent.core.inbox.EventSource.SLACK, com.superagent.core.inbox.EventSource.QQ_BOT);
        if (!reachable.contains(e.source())) {
            throw new IllegalArgumentException("这个来源不能直接在简报里回复");
        }
        com.superagent.event.channel.ChannelOutboxService outbox =
                outboxProvider == null ? null : outboxProvider.getIfAvailable();
        if (outbox == null) {
            throw new IllegalStateException("出站渠道不可用");
        }
        var message = outbox.enqueue(owner, e.source(), body,
                com.superagent.core.channel.ChannelSendOrigin.PASSIVE_REPLY,
                "reply:" + e.id() + ":" + Integer.toHexString(body.hashCode()), "text",
                com.superagent.core.channel.ChannelOutboxMessage.EMPLOYEE, null, e.externalId());
        return new Reply(message.id(), message.status());
    }

    public InboxDigestDto compose(String owner) {
        Instant now = clock.get();
        Instant since = now.minus(Duration.ofHours(24));
        List<InboxEvent> recent = events.recent(owner, RECENT).stream()
                .filter(e -> e.receivedAt() != null && !e.receivedAt().isBefore(since)).toList();
        // Project traffic gets its own section, but only for projects the owner is still a member of.
        List<InboxEvent> personal = recent.stream()
                .filter(e -> e.projectId() == null || e.projectId().isBlank()).toList();
        List<InboxDigestDto.ProjectGroup> projectGroups = projectGroups(owner, recent);
        List<String> openTodos = todos.list(owner).stream()
                .filter(t -> t.status() == InboxTodo.TodoStatus.OPEN).map(InboxTodo::title).toList();
        return composeFrom(personal, openTodos, now, projectGroups);
    }

    /**
     * Messages grouped by the project they feed, limited to the owner's own projects. Without a project store
     * membership can't be checked, so nothing is exposed rather than guessing.
     */
    private List<InboxDigestDto.ProjectGroup> projectGroups(String owner, List<InboxEvent> recent) {
        if (projects == null) {
            return List.of();
        }
        java.util.Set<String> mine = new java.util.HashSet<>(projects.projectsOf(owner));
        if (mine.isEmpty()) {
            return List.of();
        }
        Map<String, List<String>> lines = new LinkedHashMap<>();
        for (InboxEvent e : recent) {
            if (e.projectId() == null || e.projectId().isBlank() || e.priority() != EventPriority.P2
                    || !mine.contains(e.projectId())) {
                continue;
            }
            lines.computeIfAbsent(e.projectId(), k -> new ArrayList<>()).add(line(e));
        }
        return lines.entrySet().stream().map(en -> {
            String name = projects.find(en.getKey())
                    .map(com.superagent.core.project.Project::name).orElse(en.getKey());
            return new InboxDigestDto.ProjectGroup(en.getKey(), name, List.copyOf(en.getValue()));
        }).toList();
    }

    /**
     * A project's daily overview, for its members: the project's own messages, with no personal to-dos. This is what
     * the project's SuperAgent will read first; the personal digest above never includes project traffic.
     */
    public InboxDigestDto composeProject(String projectId) {
        Instant now = clock.get();
        Instant since = now.minus(Duration.ofHours(24));
        List<InboxEvent> recent = events.recentForProject(projectId, RECENT).stream()
                .filter(e -> e.receivedAt() != null && !e.receivedAt().isBefore(since)).toList();
        return composeFrom(recent, List.of(), now, List.of());
    }

    private static InboxDigestDto composeFrom(List<InboxEvent> recent, List<String> openTodos, Instant now,
                                              List<InboxDigestDto.ProjectGroup> projectGroups) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        List<InboxDigestDto.Missed> missed = new ArrayList<>();
        for (InboxEvent e : recent) {
            if (e.priority() == EventPriority.P2) {
                String chat = e.chatName() == null || e.chatName().isBlank() ? "私聊" : e.chatName();
                groups.computeIfAbsent(chat, k -> new ArrayList<>()).add(line(e));
                sources.putIfAbsent(chat, e.source());
            } else if ((e.priority() == EventPriority.P0 || e.priority() == EventPriority.P1)
                    && e.handling() == null) {
                missed.add(new InboxDigestDto.Missed(e.id(), e.priority().name(), e.senderName(), clip(e.text(), 160)));
            }
        }

        List<InboxDigestDto.Group> out = groups.entrySet().stream()
                .map(g -> new InboxDigestDto.Group(g.getKey(), sources.get(g.getKey()), List.copyOf(g.getValue())))
                .toList();
        return new InboxDigestDto(LocalDate.ofInstant(now, ZONE).toString(), out, openTodos, missed,
                text(out, openTodos, missed, projectGroups), projectGroups);
    }

    private static String line(InboxEvent e) {
        return "· " + (e.senderName() == null ? "" : e.senderName() + "：") + clip(e.text(), 120);
    }

    private static String text(List<InboxDigestDto.Group> groups, List<String> todos,
                               List<InboxDigestDto.Missed> missed, List<InboxDigestDto.ProjectGroup> projects) {
        StringBuilder out = new StringBuilder();
        if (!missed.isEmpty()) {
            out.append("### 还没处理的要紧消息\n");
            missed.forEach(m -> out.append("- [").append(m.priority()).append("] ")
                    .append(m.from() == null ? "" : m.from() + "：").append(m.text()).append('\n'));
            out.append('\n');
        }
        if (!todos.isEmpty()) {
            out.append("### 你的待办\n");
            todos.forEach(t -> out.append("- ").append(t).append('\n'));
            out.append('\n');
        }
        if (!groups.isEmpty()) {
            out.append("### 群里的消息\n");
            for (InboxDigestDto.Group g : groups) {
                out.append("**").append(g.chat()).append("**\n");
                g.lines().forEach(l -> out.append(l).append('\n'));
            }
        }
        if (!projects.isEmpty()) {
            out.append("\n### 项目里的消息\n");
            for (InboxDigestDto.ProjectGroup g : projects) {
                out.append("**").append(g.name()).append("**\n");
                g.lines().forEach(l -> out.append(l).append('\n'));
            }
        }
        return out.isEmpty() ? "今天没有需要汇总的消息。" : out.toString().strip();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').strip();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
