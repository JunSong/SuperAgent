package com.superagent.requirement;

import com.superagent.api.requirement.RequirementDtos;
import com.superagent.api.settings.RequirementSettingsDto;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.requirement.NeedsYou;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementScopeProposal;
import com.superagent.core.requirement.RequirementScopeProposalStore;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.core.requirement.RequirementStore;
import com.superagent.core.requirement.RequirementTaskLinks;
import com.superagent.core.requirement.RequirementTrailStore;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.RequirementSettingsService;
import com.superagent.platform.settings.SettingsService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.superagent.core.requirement.RequirementSource.scopeOf;

/**
 * The requirement space. A requirement says what to do (title, description) and whether it's done (status); agents
 * fill it in, do it through tasks and check it, and a person only acts when it needs them (approve, confirm done,
 * stuck). Requirements live in SuperAgent's own database; what's ours alone — the tasks done for each, its tags and
 * its progress record — is kept here.
 *
 * <p>{@code user} is always the person on whose behalf something happens (the caller, or whoever set an agent off);
 * {@code actor} is how the progress record names who did it: a user id, or {@code agent:<id>}.
 */
@Service
public class RequirementService implements RequirementTaskLinks, com.superagent.core.requirement.RequirementOverview {

    private static final Logger log = LoggerFactory.getLogger(RequirementService.class);
    static final int MAX_TAGS = 5;
    /** The page PRD is a whole HTML style draft; 64 KB is enough for one page and keeps the detail light. */
    static final int MAX_PAGE_PRD_BYTES = 64 * 1024;
    static final int TAG_CHARS = 32;
    /** Done requirements stay on the board this long; older ones are only in "earlier". */
    static final java.time.Duration DONE_SHOWN = java.time.Duration.ofDays(14);

    private final RequirementSource source;
    private final RequirementStore store;
    private final RequirementTrailStore trail;
    private final TaskStore tasks;
    private final ChatStore runs;
    private final ProjectItemStore items;
    private final UserStore users;
    private final AgentStore agents;
    private ProjectAccess projects; // null in tests: everyone is a member of everything
    private RequirementAssistant assistant; // null in tests: nothing is filled in or checked by a model
    private RequirementScopeProposalStore scopeProposals; // null in tests: no scope-change proposals
    private org.springframework.context.ApplicationEventPublisher events; // null in tests: no to-do items
    private SettingsService settings; // null in tests: default child concurrency limit
    private RequirementSettingsService requirementSettings; // null in tests: built-in requirements
    private com.superagent.core.audit.AuditRecorder audit; // null in tests: nothing recorded

    @Autowired(required = false)
    void setSettings(SettingsService settings) {
        this.settings = settings;
    }

    @Autowired(required = false)
    void setAudit(com.superagent.core.audit.AuditRecorder audit) {
        this.audit = audit;
    }

    @Autowired(required = false)
    void setRequirementSettings(RequirementSettingsService requirementSettings) {
        this.requirementSettings = requirementSettings;
    }

    @Autowired(required = false)
    void setScopeProposals(RequirementScopeProposalStore scopeProposals) {
        this.scopeProposals = scopeProposals;
    }

    @Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }
    private final ExecutorService background = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "requirement-assistant");
        t.setDaemon(true);
        return t;
    });

    public RequirementService(RequirementSource source, RequirementStore store, RequirementTrailStore trail,
                              TaskStore tasks, ChatStore runs, ProjectItemStore items, UserStore users, AgentStore agents) {
        this.source = source;
        this.store = store;
        this.trail = trail;
        this.tasks = tasks;
        this.runs = runs;
        this.items = items;
        this.users = users;
        this.agents = agents;
    }

    @Autowired(required = false)
    void setProjects(ProjectAccess projects) {
        this.projects = projects;
    }

    @Autowired(required = false)
    void setAssistant(RequirementAssistant assistant) {
        this.assistant = assistant;
    }

    @PreDestroy
    void stop() {
        background.shutdownNow();
    }

    // --- reading ---

    /**
     * Approved to-do requirements nobody has started and nothing is waiting on: the planner may turn the first one
     * into a task. The company pool gives none. Highest priority first, then board order.
     */
    public List<Requirement> readyToPlan(String projectId) {
        if (projectId == null || externalRequirements()) {
            return List.of();
        }
        Bound b = bound(projectId);
        List<Requirement> all = b.source.list(b.binding);
        Map<String, List<Requirement>> kids = childrenMap(all);
        List<Requirement> candidates = all.stream()
                .filter(r -> !kids.containsKey(r.ref()))
                .filter(r -> r.approved() && r.status() == RequirementStatus.TODO && r.needsYou() == null)
                .sorted(Comparator.comparing(Requirement::priority).thenComparingInt(Requirement::sortOrder)
                        .thenComparing(Requirement::key))
                .toList();
        int limit = childConcurrencyLimit();
        Map<String, Integer> active = new HashMap<>();
        List<Requirement> ready = new ArrayList<>();
        for (Requirement r : candidates) {
            if (r.parentRef() == null) {
                ready.add(r);
                continue;
            }
            String parentRef = Requirement.ref(r.source(), r.parentRef());
            int doing = active.computeIfAbsent(parentRef, ref -> (int) all.stream()
                    .filter(x -> x.source().equals(r.source()) && r.parentRef().equals(x.parentRef()))
                    .filter(x -> x.status() == RequirementStatus.DOING).count());
            if (doing >= limit) {
                continue;
            }
            active.put(parentRef, doing + 1);
            ready.add(r);
        }
        return ready;
    }

    private int childConcurrencyLimit() {
        return settings == null ? SettingsService.DEFAULT_REQUIREMENT_CHILD_CONCURRENCY_LIMIT
                : settings.requirementChildConcurrencyLimit();
    }

    public RequirementDtos.Board board(String projectId, String user) {
        return board(projectId, user, true, null);
    }

    /**
     * {@code topLevelOnly}: leave out child requirements (the default board view); {@code parentRef}: show only
     * that parent's children instead. A parent with children is shown with its aggregated status, needs-you and
     * child progress.
     */
    public RequirementDtos.Board board(String projectId, String user, boolean topLevelOnly, String parentRef) {
        requireVisible(projectId, user);
        if (externalRequirements()) {
            return new RequirementDtos.Board(projectId, false, List.of(), List.of(), 0, projectName(projectId, user),
                    RequirementSettingsService.EXTERNAL, externalConnectorName());
        }
        Bound b = bound(projectId);
        Map<String, List<String>> taskIds = trail.tasksByRequirement(scopeOf(projectId));
        Map<String, List<RequirementTrailStore.Tag>> tags = trail.tagsByRequirement(scopeOf(projectId));
        String projectName = projectName(projectId, user);
        boolean writable = writable(projectId);
        boolean admin = projectId == null && admin(user);
        Instant shownSince = Instant.now().minus(DONE_SHOWN);
        List<Requirement> all = new ArrayList<>(b.source.list(b.binding));
        Map<String, List<Requirement>> kidsByParent = childrenMap(all);
        Set<String> hiddenParents = new HashSet<>();
        for (Requirement r : all) {
            if (r.parentRef() != null) {
                continue;
            }
            List<Requirement> kids = kidsByParent.getOrDefault(r.ref(), List.of());
            Requirement effective = kids.isEmpty() ? r : aggregate(r, kids);
            if (effective.status() == RequirementStatus.DONE && effective.updatedAt() != null
                    && effective.updatedAt().isBefore(shownSince)) {
                hiddenParents.add(r.ref());
            }
        }
        String wantedParent = normalizeParentRef(parentRef);
        List<RequirementDtos.Card> cards = new ArrayList<>();
        int working = 0;
        for (Requirement r : all) {
            List<Requirement> kids = kidsByParent.getOrDefault(r.ref(), List.of());
            Requirement effective = kids.isEmpty() ? r : aggregate(r, kids);
            Requirement withTags = effective.withTags(names(tags.getOrDefault(r.ref(), List.of())));
            List<Task> its = visibleTasks(projectId, user, taskIds.getOrDefault(r.ref(), List.of()));
            working += (int) its.stream().filter(RequirementService::running).count();
            if (effective.parentRef() != null) {
                if (hiddenParents.contains(Requirement.ref(effective.source(), effective.parentRef()))) {
                    continue;
                }
            } else if (hiddenParents.contains(effective.ref())) {
                continue;
            }
            boolean keep = wantedParent != null ? wantedParent.equals(effective.parentRef())
                    : !topLevelOnly || effective.parentRef() == null;
            if (!keep) {
                continue;
            }
            cards.add(card(withTags, its, projectName, canEdit(effective, user, writable, admin), kids));
        }
        cards.sort(BOARD_ORDER);
        return new RequirementDtos.Board(projectId, writable, cards, vocabulary(tags), working, projectName,
                RequirementSettingsService.BUILTIN, null);
    }

    /** Children keyed by their parent's {@code source:key}. */
    private static Map<String, List<Requirement>> childrenMap(List<Requirement> all) {
        Map<String, List<Requirement>> map = new LinkedHashMap<>();
        for (Requirement r : all) {
            if (r.parentRef() != null) {
                map.computeIfAbsent(Requirement.ref(r.source(), r.parentRef()), k -> new ArrayList<>()).add(r);
            }
        }
        return map;
    }

    /** A parent with children is a container: its status and needs-you come from its children. */
    private Requirement aggregate(Requirement parent, List<Requirement> kids) {
        boolean allDone = !kids.isEmpty() && kids.stream().allMatch(k -> k.status() == RequirementStatus.DONE);
        boolean anyDoing = kids.stream().anyMatch(k -> k.status() == RequirementStatus.DOING);
        RequirementStatus status = allDone ? RequirementStatus.DONE
                : anyDoing ? RequirementStatus.DOING : RequirementStatus.TODO;
        List<Requirement> pending = kids.stream().filter(k -> k.needsYou() != null).toList();
        NeedsYou needs = pending.isEmpty() ? null : pending.get(0).needsYou();
        String note = null;
        if (!pending.isEmpty()) {
            Requirement first = pending.get(0);
            String one = first.label() + "「" + first.title() + "」" + needsName(lower(first.needsYou()))
                    + (first.needsNote() == null || first.needsNote().isBlank() ? "" : "：" + first.needsNote());
            note = pending.size() == 1 ? one : pending.size() + " 个子需求需要你：" + one + " 等";
        }
        Instant updated = kids.stream().map(Requirement::updatedAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(parent.updatedAt());
        return new Requirement(parent.id(), parent.projectId(), parent.source(), parent.key(), parent.title(),
                parent.description(), parent.pagePrd(), status, needs, note, parent.priority(), parent.approved(),
                parent.origin(), parent.owner(), parent.createdBy(), parent.externalUrl(), parent.tags(),
                parent.createdAt(), updated, parent.sortOrder(), parent.parentRef());
    }

    private static String normalizeParentRef(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.strip();
        if (s.startsWith("#")) {
            s = s.substring(1).strip();
        }
        return s.isEmpty() ? null : s;
    }

    public RequirementDtos.Detail detail(String projectId, String key, String user) {
        requireVisible(projectId, user);
        Bound b = bound(projectId);
        Requirement r = withTags(require(b, key));
        boolean writable = writable(projectId);
        boolean admin = projectId == null && admin(user);
        List<Requirement> siblings = siblingsOf(b);
        List<Requirement> kids = siblings.stream()
                .filter(x -> x.source().equals(r.source()) && r.key().equals(x.parentRef())).toList();
        Requirement effective = kids.isEmpty() ? r : aggregate(r, kids);
        List<Task> its = visibleTasks(projectId, user, trail.tasks(scopeOf(projectId), r.ref()));
        BigDecimal spend = its.stream().map(Task::spend).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<RequirementDtos.TaskRef> taskRefs = its.stream().map(t -> new RequirementDtos.TaskRef(t.id(), t.title(),
                lower(t.status()), t.spend(), t.updatedAt())).toList();
        Set<String> visibleTaskIds = new LinkedHashSet<>(its.stream().map(Task::id).toList());
        List<RequirementDtos.Event> events = new ArrayList<>(trail.events(scopeOf(projectId), r.ref()).stream()
                .filter(e -> projectId != null || e.taskId() == null || visibleTaskIds.contains(e.taskId()))
                .map(e -> new RequirementDtos.Event(e.action(), e.detail(), e.reason(), e.taskId(), e.actor(),
                        actorName(e.actor()), e.at())).toList());
        java.util.Collections.reverse(events); // newest first
        var card = card(effective, its, projectName(projectId, user), canEdit(effective, user, writable, admin), kids);
        Requirement parent = r.parentRef() == null ? null : siblings.stream()
                .filter(x -> x.source().equals(r.source()) && x.key().equals(r.parentRef())).findFirst().orElse(null);
        List<RequirementDtos.Child> children = kids.stream().map(k -> {
            List<Task> kt = visibleTasks(projectId, user, trail.tasks(scopeOf(projectId), k.ref()));
            int done = (int) kt.stream().filter(t -> t.status() == TaskStatus.DONE).count();
            return new RequirementDtos.Child(k.key(), k.label(), k.title(), lower(k.status()), lower(k.priority()),
                    k.needsYou() == null ? null : lower(k.needsYou()), k.needsNote(), kt.size(), done,
                    canEdit(k, user, writable, admin));
        }).toList();
        RequirementDtos.ScopeProposal scopeProposal = scopeProposals == null ? null
                : scopeProposals.pending(scopeOf(projectId), r.ref())
                .map(p -> new RequirementDtos.ScopeProposal(p.title(), p.description(), p.reason(), p.createdAt()))
                .orElse(null);
        return new RequirementDtos.Detail(card, r.description(), r.pagePrd(), r.owner(), personName(r.owner()), r.createdBy(),
                r.externalUrl(), taskRefs, spend, events, r.createdAt(), scopeProposal,
                r.parentRef(), parent == null ? null : parent.label(), parent == null ? null : parent.title(), children);
    }

    /** Every requirement of the project, for parent/child lookups. */
    private List<Requirement> siblingsOf(Bound b) {
        return b.source.list(b.binding);
    }

    /** For agents: one requirement's text, its tasks and its record, readably. */
    public String describe(String projectId, String key, String user) {
        RequirementDtos.Detail d = detail(projectId, key, user);
        StringBuilder sb = new StringBuilder(d.card().label()).append(" ")
                .append(d.card().title())
                .append("\n状态：").append(statusName(d.card().status()))
                .append(d.card().needsYou() == null ? "" : "（需要人：" + needsName(d.card().needsYou())
                        + (d.card().needsNote() == null ? "" : "，" + d.card().needsNote()) + "）")
                .append("\n优先级：").append(d.card().priority())
                .append(d.card().tags().isEmpty() ? "" : "\n标签：" + String.join("、", d.card().tags()))
                .append("\n\n说明：\n").append(d.description() == null || d.description().isBlank() ? "（无）"
                        : d.description());
        if (!d.tasks().isEmpty()) {
            sb.append("\n\n任务：");
            d.tasks().forEach(t -> sb.append("\n- ").append(t.id()).append(" ").append(t.title()).append("（").append(t.status()).append("）"));
        }
        if (!d.events().isEmpty()) {
            sb.append("\n\n推进记录（最近的在前）：");
            d.events().stream().limit(10).forEach(e -> sb.append("\n- ").append(e.action()).append("：")
                    .append(e.detail() == null ? "" : e.detail()).append(e.reason() == null ? "" : "（" + e.reason() + "）"));
        }
        return sb.toString();
    }

    /** For agents and the lead's prompt: the project's requirements, one line each, open ones first. */
    public String summary(String projectId, String user, String status, String tag) {
        String wantTag = tag == null || tag.isBlank() ? null : tag.strip();
        RequirementDtos.Board b = board(projectId, user, wantTag == null, null);
        Set<String> taggedParents = new HashSet<>();
        if (wantTag != null) {
            b.cards().stream().filter(c -> c.childCount() > 0 && c.tags().contains(wantTag))
                    .forEach(c -> taggedParents.add(c.key()));
        }
        List<RequirementDtos.Card> shown = b.cards().stream()
                .filter(c -> status == null || c.status().equalsIgnoreCase(status))
                .filter(c -> wantTag == null || c.tags().contains(wantTag)
                        || (c.parentRef() != null && taggedParents.contains(c.parentRef()))).toList();
        if (shown.isEmpty()) {
            return "没有符合条件的需求。" + (b.tags().isEmpty() ? "" : "\n标签：" + tagLine(b.tags()));
        }
        StringBuilder sb = new StringBuilder();
        for (RequirementDtos.Card c : shown) {
            sb.append(c.label()).append(" ").append(c.title())
                    .append(" | ").append(statusName(c.status()))
                    .append(" | ").append(c.priority())
                    .append(c.tags().isEmpty() ? "" : " | " + String.join("、", c.tags()))
                    .append(c.needsYou() == null ? "" : " | 需要人：" + needsName(c.needsYou()))
                    .append(c.activity() == null ? "" : " | " + c.activity()).append("\n");
        }
        if (!b.tags().isEmpty()) {
            sb.append("标签：").append(tagLine(b.tags()));
        }
        return sb.toString().strip();
    }

    /** Open requirements and what waits on a person, for the prompt of an agent in a project; capped. */
    @Override
    public Optional<String> forAgent(String agentId, String user) {
        if (externalRequirements()) {
            return Optional.of("## 需求\n公司需求在外部软件「" + externalConnectorName() + "」里管理：需求的新建、查看和修改都在那边进行。"
                    + "需要读写需求时，用这个连接器的 MCP 工具；内置需求工具已停用。");
        }
        if (projects == null || agentId == null || user == null) {
            return Optional.empty();
        }
        Optional<String> projectId = projects.projectOfAgent(agentId);
        if (projectId.isEmpty() || (user != null && !projects.member(projectId.get(), user))) {
            return Optional.empty();
        }
        RequirementDtos.Board b = board(projectId.get(), user);
        List<RequirementDtos.Card> open = b.cards().stream()
                .filter(c -> !"done".equals(c.status()) && !"parked".equals(c.status())).limit(30).toList();
        StringBuilder sb = new StringBuilder("## 项目的需求\n需求 = 项目里要做的一件事（做什么、做完了没有），用 requirement_* 工具读写。"
                + "读写项目需求时传 project=" + projectId.get() + "。用户提到要做的事时，先看是不是已有的需求；"
                + "不要自己建需求，用户让你记才建。建任务时在参数表「所属需求」里写上编号。\n");
        if (open.isEmpty()) {
            sb.append("现在没有未完成的需求。");
        } else {
            open.forEach(c -> sb.append("- ").append(c.label()).append(" ")
                    .append(c.title()).append("（")
                    .append(statusName(c.status())).append(c.needsYou() == null ? "" : "，需要人：" + needsName(c.needsYou()))
                    .append("）\n"));
        }
        return Optional.of(sb.toString().strip());
    }

    // --- writing ---

    /** A person's new requirement (approved), or an agent's proposal ({@code proposed}). */
    public Requirement create(String projectId, String user, String actor, RequirementDtos.Create c, RequirementOrigin origin,
                              boolean proposed) {
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        String title = title(c.title());
        boolean approved = !proposed;
        String wantedParent = normalizeParentRef(c.parentRef());
        Requirement parent = wantedParent == null ? null : validateParent(b, projectId, null, c.parentRef());
        RequirementPriority p = priority(c.priority(), parent == null ? RequirementPriority.NORMAL : parent.priority());
        Requirement r = b.source.create(b.binding, new RequirementSource.Draft(title, blankToNull(c.description()),
                pagePrd(c.pagePrd()), p, origin, approved, owner(projectId, user), user,
                parent == null ? null : parent.key()));
        List<RequirementTrailStore.Tag> tags = tagsOf(c.tags(), !actor.startsWith("agent:"));
        if (!tags.isEmpty()) {
            trail.setTags(scopeOf(projectId), r.ref(), tags);
        }
        record(r, "CREATED", title, proposed ? "提议，等人批准" : null, null, actor);
        if (parent != null) {
            record(r, "PARENTED", "挂到父需求 " + parent.label() + " " + parent.title(), null, null, actor);
            record(parent, "SPLIT", "拆出子需求 " + r.label() + " " + r.title(), null, null, actor);
        }
        if (r.needsYou() != null && events != null) {
            events.publishEvent(new NoticeEvents.RequirementNeedsYou(r.owner(), projectId, r.key(), r.label(), r.title(),
                    lower(r.needsYou()), "提议的需求，等你批准"));
        }
        refineSoon(b, r);
        return withTags(r);
    }

    /** Only the fields given change. Tags given by a person replace the person-set ones; an agent's add to them. */
    public Requirement update(String projectId, String key, String user, String actor, RequirementDtos.Update u) {
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        requirePoolEditor(r, user);
        Bound target = b;
        boolean person = !actor.startsWith("agent:");
        boolean unparent = false;
        Requirement newParent = null;
        if (u.parentRef() != null) {
            String wanted = normalizeParentRef(u.parentRef());
            if (wanted == null) {
                unparent = true;
            } else if (!wanted.equals(r.parentRef())) {
                newParent = validateParent(target, projectId, r, u.parentRef());
            }
        }
        if (u.title() != null || u.description() != null || u.priority() != null || u.pagePrd() != null) {
            RequirementPriority p = priority(u.priority(), r.priority());
            Requirement changed = r.withContent(u.title() == null ? r.title() : title(u.title()),
                    u.description() == null ? r.description() : blankToNull(u.description()), p);
            if (u.pagePrd() != null) {
                changed = changed.withPagePrd(pagePrd(u.pagePrd()));
            }
            r = persist(target, changed);
            record(r, "EDITED", changedFields(u), null, null, actor);
        }
        if (u.sortOrder() != null) {
            r = persist(target, r.withSortOrder(u.sortOrder()));
            record(r, "EDITED", "顺序", null, null, actor);
        }
        if (u.tags() != null) {
            List<RequirementTrailStore.Tag> current = trail.tags(scopeOf(projectId), r.ref());
            List<RequirementTrailStore.Tag> next = person ? tagsOf(u.tags(), true)
                    : merge(current, tagsOf(u.tags(), false));
            if (person) { // what an agent added and the person kept stays the agent's
                Set<String> agentTags = new java.util.HashSet<>(names(current.stream().filter(t -> !t.byPerson()).toList()));
                next = next.stream().map(t -> agentTags.contains(t.tag()) ? new RequirementTrailStore.Tag(t.tag(), false) : t).toList();
            }
            trail.setTags(scopeOf(projectId), r.ref(), next);
        }
        if (unparent && r.parentRef() != null) {
            String old = r.parentRef();
            r = persist(target, r.withParentRef(null));
            record(r, "UNPARENTED", "从父需求 #" + old + " 移到顶层", null, null, actor);
        } else if (newParent != null) {
            String old = r.parentRef();
            r = persist(target, r.withParentRef(newParent.key()));
            if (old == null) {
                record(r, "PARENTED", "挂到父需求 " + newParent.label() + " " + newParent.title(), null, null, actor);
            } else {
                record(r, "REPARENTED", "从父需求 #" + old + " 移到 " + newParent.label() + " " + newParent.title(),
                        null, null, actor);
            }
            record(newParent, "SPLIT", "拆出子需求 " + r.label() + " " + r.title(), null, null, actor);
        }
        return withTags(r);
    }

    /** A parent must exist in the same source, be top-level itself, and hold no tasks directly. */
    private Requirement validateParent(Bound target, String projectId, Requirement child, String raw) {
        String key = normalizeParentRef(raw);
        if (key == null) {
            throw new IllegalArgumentException("请选择父需求");
        }
        if (child != null && key.equals(child.key())) {
            throw new IllegalArgumentException("不能把需求设为自己的父需求");
        }
        if (child != null && hasChildren(target, child)) {
            throw new IllegalArgumentException("这条需求下已有子需求，不能把它改成子需求；需求只有两层");
        }
        Requirement parent = target.source.get(target.binding, key)
                .orElseThrow(() -> new IllegalArgumentException("找不到父需求：" + raw));
        if (parent.parentRef() != null) {
            throw new IllegalArgumentException("需求只能有两层：所选父需求「" + parent.label() + " " + parent.title()
                    + "」本身是子需求，不能再作为父需求");
        }
        if (!trail.tasks(scopeOf(projectId), parent.ref()).isEmpty()) {
            throw new IllegalArgumentException("父需求不能直接挂任务：父需求「" + parent.label() + " " + parent.title()
                    + "」下已有任务，请先把任务移到子需求或解除关联");
        }
        return parent;
    }

    private boolean hasChildren(Bound b, Requirement r) {
        return b.source.list(b.binding).stream()
                .anyMatch(x -> x.source().equals(r.source()) && r.key().equals(x.parentRef()));
    }

    /** What a person does on a card: approve / reject / done / not-done / continue / reopen / park / resume. */
    public Requirement act(String projectId, String key, String user, String action, String note) {
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        String a = action == null ? "" : action.strip().toLowerCase(Locale.ROOT);
        Requirement r = require(b, key);
        requirePoolEditor(r, user);
        boolean confirm = confirming(a, r);
        if (confirm && !mayConfirm(r, user)) {
            throw new RequirementForbiddenException("只有项目负责人能确认需求的范围和结果；成员可以编辑需求或给项目 SuperAgent 下指令");
        }
        boolean parentWithKids = hasChildren(b, r);
        if (parentWithKids && statusAction(a)) {
            throw new IllegalArgumentException("父需求的状态由子需求汇总，不能直接修改；请在子需求上操作");
        }
        Requirement next = switch (a) {
            case "approve" -> {
                need(r.needsYou() == NeedsYou.APPROVE, "这条需求不在等批准");
                record(r, "APPROVED", null, blankToNull(note), null, user);
                yield persist(b, r.approve());
            }
            case "reject" -> {
                need(r.needsYou() == NeedsYou.APPROVE, "只有等批准的需求能拒绝");
                need(!parentWithKids, "这条需求下还有子需求，请先处理或移走子需求再删除");
                record(r, "REJECTED", null, blankToNull(note), null, user);
                b.source.delete(b.binding, r.key());
                if (events != null) {
                    events.publishEvent(new NoticeEvents.RequirementNeedsYou(r.owner(), projectId, r.key(), r.label(),
                            r.title(), null, null));
                }
                yield r;
            }
            case "done" -> {
                need(r.status() == RequirementStatus.DOING, "只有进行中的需求能确认做完");
                record(r, "DONE", "人确认做完", blankToNull(note), null, user);
                yield persist(b, r.withStatus(RequirementStatus.DONE));
            }
            case "not-done" -> {
                need(r.needsYou() == NeedsYou.CONFIRM_DONE, "这条需求不在等你确认");
                record(r, "NOT_DONE", "人说还没做完", blankToNull(note), null, user);
                yield persist(b, r.withNeeds(null, null));
            }
            case "continue" -> {
                need(r.needsYou() == NeedsYou.STUCK, "这条需求没有卡住");
                record(r, "CONTINUE", "继续", blankToNull(note), null, user);
                yield persist(b, r.withNeeds(null, null));
            }
            case "accept-scope" -> {
                need(r.needsYou() == NeedsYou.SCOPE_CHANGE, "这条需求不在等你确认改范围");
                RequirementScopeProposal p = pendingScopeProposal(projectId, r);
                scopeProposals.save(p.decided(RequirementScopeProposal.APPROVED, user, blankToNull(note), Instant.now()));
                record(r, "SCOPE_CHANGED", "同意改范围", p.reason(), null, user);
                Requirement changed = r.withContent(p.title(), p.description(), r.priority());
                yield persist(b, changed.withNeeds(null, null).withStatus(RequirementStatus.TODO));
            }
            case "reject-scope" -> {
                need(r.needsYou() == NeedsYou.SCOPE_CHANGE, "这条需求不在等你确认改范围");
                RequirementScopeProposal p = pendingScopeProposal(projectId, r);
                scopeProposals.save(p.decided(RequirementScopeProposal.REJECTED, user, blankToNull(note), Instant.now()));
                record(r, "SCOPE_KEPT", "保持原范围", blankToNull(note), null, user);
                yield persist(b, r.withNeeds(NeedsYou.STUCK, "保持原范围，可继续或搁置"));
            }
            case "reopen" -> transition(b, r, RequirementStatus.DOING, "重开", note, user);
            case "park" -> transition(b, r, RequirementStatus.PARKED, "搁置", note, user);
            case "resume" -> transition(b, r, RequirementStatus.TODO, "恢复", note, user);
            case "delete" -> {
                need(!parentWithKids, "这条需求下还有子需求，请先处理或移走子需求再删除");
                record(r, "DELETED", null, blankToNull(note), null, user);
                b.source.delete(b.binding, r.key());
                if (r.needsYou() != null && events != null) { // clears the notice it was waiting on
                    events.publishEvent(new NoticeEvents.RequirementNeedsYou(r.owner(), projectId, r.key(), r.label(),
                            r.title(), null, null));
                }
                yield r;
            }
            default -> {
                if (!a.startsWith("to-")) {
                    throw new IllegalArgumentException("不认识的操作：" + action);
                }
                yield moveByPerson(b, r, parseStatus(a.substring(3)), note, user);
            }
        };
        if (confirm) {
            recordConfirmAudit(r, a, user, note);
        }
        return withTags(next);
    }

    /**
     * Whether an action answers what a requirement waits on — approve / reject a proposal, confirm done, say it is
     * not done, continue after being stuck, accept or keep a scope change — rather than editing the requirement.
     * Dragging a card answers it too: a proposal counts as approved and whatever it was waiting on is cleared, and
     * dragging to done confirms it is done. Removing a proposal or a requirement waiting on a person is answering it.
     */
    private static boolean confirming(String action, Requirement r) {
        return switch (action) {
            case "approve", "reject", "done", "not-done", "continue", "accept-scope", "reject-scope" -> true;
            case "delete" -> !r.approved() || r.needsYou() != null;
            default -> action.startsWith("to-")
                    && (!r.approved() || r.needsYou() != null || "to-done".equals(action));
        };
    }

    /** A project's requirement is confirmed by its owner; its members edit and work on it (docs/superagent-project.html §8). */
    private boolean mayConfirm(Requirement r, String user) {
        return r.projectId() == null || projects == null || projects.owns(r.projectId(), user);
    }

    private void recordConfirmAudit(Requirement r, String action, String user, String note) {
        if (audit == null) {
            return;
        }
        String recorded = switch (action) {
            case "approve" -> "requirement.approve";
            case "reject" -> "requirement.reject";
            case "done" -> "requirement.done";
            case "not-done" -> "requirement.not_done";
            case "continue" -> "requirement.continue";
            case "accept-scope" -> "requirement.scope.accept";
            case "reject-scope" -> "requirement.scope.reject";
            default -> "requirement.confirm";
        };
        String detail = (action.startsWith("to-") ? action : "")
                + (note == null || note.isBlank() ? "" : " " + note.strip());
        audit.record(user, recorded, "requirement", r.key(), r.title(), detail.isBlank() ? null : detail.strip());
    }

    /**
     * An agent moving a requirement: to doing, parked, back to to-do, or done — done only with a {@code summary} of
     * what in the description was achieved (the check the record keeps).
     */
    public Requirement transitionAsAgent(String projectId, String key, String user, String actor, String status,
                                         String summary) {
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        requirePoolEditor(r, user);
        if (hasChildren(b, r)) {
            throw new IllegalArgumentException("父需求的状态由子需求汇总，不能直接移动；请在子需求上操作");
        }
        RequirementStatus to = parseStatus(status);
        if (to == RequirementStatus.DONE && (summary == null || summary.isBlank())) {
            throw new IllegalArgumentException("置为完成要写核对结论：说明里的每一点做到了什么");
        }
        if (to == RequirementStatus.DOING && !r.approved()) {
            throw new IllegalArgumentException("这条需求还没被批准，不能开始做");
        }
        return withTags(transition(b, r, to, to == RequirementStatus.DONE ? "核对通过" : null, summary, actor));
    }

    /** An agent saying the requirement needs a person: stuck, or please confirm it's done. */
    public Requirement ask(String projectId, String key, String user, String actor, String kind, String note) {
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        requirePoolEditor(r, user);
        NeedsYou needs = switch (kind == null ? "" : kind.strip().toLowerCase(Locale.ROOT)) {
            case "stuck" -> NeedsYou.STUCK;
            case "confirm_done", "confirm-done" -> NeedsYou.CONFIRM_DONE;
            default -> throw new IllegalArgumentException("kind 只能是 stuck 或 confirm_done");
        };
        record(r, "ASKED", needsName(lower(needs)), blankToNull(note), null, actor);
        return withTags(persist(b, r.withNeeds(needs, blankToNull(note))));
    }

    public void note(String projectId, String key, String user, String actor, String action, String text) {
        requireMember(projectId, user);
        Requirement r = require(bound(projectId), key);
        requirePoolEditor(r, user);
        record(r, "NOTE", blankToNull(action), blankToNull(text), null, actor);
    }

    // --- scope-change proposals ---

    /**
     * Drafts a scope change for a stuck requirement: the proposed title and description wait for the owner to accept
     * ({@code accept-scope}) or keep the current scope ({@code reject-scope}). Built-in requirements only; one
     * review per requirement.
     */
    public Requirement proposeScope(String projectId, String key, String user, String actor, String title,
                                    String description, String reason) {
        need(scopeProposals != null, "改范围提议不可用");
        requireWritable(projectId, user);
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        requirePoolEditor(r, user);
        need(scopeProposals.latest(scopeOf(projectId), r.ref()).isEmpty(), "这条需求已经评估过改范围");
        need(r.needsYou() == NeedsYou.STUCK, "只有卡住的需求才提议改范围");
        String newTitle = title == null || title.isBlank() ? r.title() : clip(title.strip(), 500);
        String newDescription = description == null ? "" : description.strip();
        need(!newDescription.isEmpty(), "改范围要给出新的说明");
        String why = reason == null ? "" : reason.strip();
        Instant now = Instant.now();
        String who = actor == null || actor.isBlank() ? "system" : actor;
        scopeProposals.save(new RequirementScopeProposal(UUID.randomUUID().toString(), scopeOf(projectId), r.ref(),
                newTitle, clip(newDescription, 16000), why, RequirementScopeProposal.PENDING, who, now, null, null,
                null));
        record(r, "SCOPE_PROPOSED", "提议改范围", why.isEmpty() ? null : clip(why, 300), null, who);
        return withTags(persist(b, r.withNeeds(NeedsYou.SCOPE_CHANGE,
                "提议改范围：" + clip(why.isEmpty() ? "说明需要调整" : why, 200))));
    }

    /** A scope review of a stuck requirement that found nothing to change: kept so it isn't reviewed again. */
    public void noteScopeChecked(String projectId, String key, String actor, String reason) {
        if (scopeProposals == null) {
            return;
        }
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        if (scopeProposals.latest(scopeOf(projectId), r.ref()).isPresent()) {
            return;
        }
        Instant now = Instant.now();
        String why = reason == null ? "" : reason.strip();
        String who = actor == null || actor.isBlank() ? "system" : actor;
        scopeProposals.save(new RequirementScopeProposal(UUID.randomUUID().toString(), scopeOf(projectId), r.ref(),
                r.title(), r.description(), why, RequirementScopeProposal.SKIPPED, who, now, now, who, null));
        record(r, "SCOPE_CHECKED", "评估过是否改范围：不用改", why.isEmpty() ? null : clip(why, 300), null, who);
    }

    private RequirementScopeProposal pendingScopeProposal(String projectId, Requirement r) {
        need(scopeProposals != null, "改范围提议不可用");
        return scopeProposals.pending(scopeOf(projectId), r.ref())
                .orElseThrow(() -> new IllegalArgumentException("没有待确认的改范围提议"));
    }

    // --- tasks ---

    @Override
    public void check(String scopeId, String key) {
        if (externalRequirements()) {
            throw new IllegalArgumentException("公司需求在外部软件里管理，不能关联内置需求");
        }
        Bound b = bound(RequirementSource.projectOf(scopeId));
        Requirement r = require(b, key);
        if (hasChildren(b, r)) {
            throw new IllegalArgumentException(r.label() + " 是父需求，不能直接挂任务；请把任务挂到它的子需求上");
        }
        if (!r.approved()) {
            throw new IllegalArgumentException(r.label() + " 还没被批准，不能为它建任务");
        }
        if (r.status() == RequirementStatus.PARKED) {
            throw new IllegalArgumentException(r.label() + " 已搁置，先恢复再为它建任务");
        }
    }

    @Override
    public List<String> link(String taskId, String scopeId, String key, String actor) {
        check(scopeId, key);
        String projectId = RequirementSource.projectOf(scopeId);
        Bound b = bound(projectId);
        Requirement r = require(b, key);
        trail.linkTask(taskId, scopeId, r.ref());
        if (r.status() == RequirementStatus.TODO) {
            r = persist(b, r.withStatus(RequirementStatus.DOING));
        } else if (r.status() == RequirementStatus.DONE || r.needsYou() == NeedsYou.CONFIRM_DONE) {
            r = persist(b, (r.status() == RequirementStatus.DONE ? r.withStatus(RequirementStatus.DOING) : r)
                    .withNeeds(null, null)); // more work for it: it isn't done (yet) after all
        }
        Optional<Task> task = tasks.findTask(taskId);
        record(r, "TASK", task.map(Task::title).orElse(taskId), null, taskId, actor);
        return names(trail.tags(scopeOf(projectId), r.ref()));
    }

    @Override
    public List<String> labelsOf(String taskId) {
        return trail.requirementsOf(taskId).stream().map(l -> label(l.ref())).toList();
    }

    @Override
    public List<String> linksOf(String taskId) {
        return trail.requirementsOf(taskId).stream().map(l -> {
            String project = RequirementSource.projectOf(l.scopeId());
            return (project == null ? "" : project) + "|" + keyOf(l.ref());
        }).toList();
    }

    @Override
    public List<String> titlesOf(String taskId) {
        return trail.requirementsOf(taskId).stream().map(l -> {
            Bound b = bound(RequirementSource.projectOf(l.scopeId()));
            return find(b, keyOf(l.ref())).map(Requirement::title).orElse(null);
        }).toList();
    }

    @Override
    public Optional<String> textOf(String taskId) {
        List<String> parts = new ArrayList<>();
        for (RequirementTrailStore.TaskLink l : trail.requirementsOf(taskId)) {
            Bound b = bound(RequirementSource.projectOf(l.scopeId()));
            find(b, keyOf(l.ref())).ifPresent(r -> {
                String text = r.title()
                        + (r.description() == null || r.description().isBlank() ? "" : "\n\n" + r.description());
                parts.add("## " + label(l.ref()) + "\n\n" + text);
            });
        }
        return parts.isEmpty() ? Optional.empty() : Optional.of(String.join("\n\n", parts));
    }

    private static String label(String ref) {
        int sep = ref.indexOf(':');
        String source = ref.substring(0, sep);
        String key = ref.substring(sep + 1);
        return RequirementSource.BUILTIN.equals(source) ? "#" + key : key;
    }

    private static String keyOf(String ref) {
        return ref.substring(ref.indexOf(':') + 1);
    }

    /** A task page must not break because the far side is down; a missing title just leaves the link out. */
    private Optional<Requirement> find(Bound b, String key) {
        try {
            return b.source.get(b.binding, key);
        } catch (RuntimeException e) {
            log.warn("reading requirement {} failed: {}", key, e.getMessage());
            return Optional.empty();
        }
    }

    /** A task done for a requirement settled: once all of its tasks have, the requirement is checked (or flagged). */
    @EventListener
    public void onTaskStatus(NoticeEvents.TaskStatusChanged e) {
        if (TenantContext.current().isEmpty()) {
            return;
        }
        // A task may serve several requirements: each settles on its own.
        for (RequirementTrailStore.TaskLink link : trail.requirementsOf(e.taskId())) {
            try {
                settle(e.taskId(), link);
            } catch (RuntimeException ex) {
                log.warn("settling requirement {} failed: {}", link.ref(), ex.getMessage());
            }
        }
    }

    private void settle(String taskId, RequirementTrailStore.TaskLink link) {
        String projectId = RequirementSource.projectOf(link.scopeId());
        Bound b = bound(projectId);
        Optional<Requirement> found = b.source.get(b.binding, keyOf(link.ref()));
        if (found.isEmpty()) {
            return;
        }
        Requirement r = found.get();
        if (r.status() != RequirementStatus.DOING) {
            return;
        }
        List<Task> its = load(trail.tasks(scopeOf(projectId), r.ref()));
        if (its.isEmpty() || its.stream().anyMatch(t -> !settled(t))) {
            return;
        }
        Task last = its.stream().max(Comparator.comparing(Task::updatedAt)).orElseThrow();
        if (last.status() == TaskStatus.ERROR) {
            String why = projectId == null ? "关联任务失败了，请查看有权访问的任务" : "任务「" + last.title() + "」失败了" + (last.error() == null ? "" : "：" + clip(last.error(), 200));
            record(r, "ASKED", "卡住了", why, last.id(), "system");
            persistQuietly(b, r.withNeeds(NeedsYou.STUCK, why));
            return;
        }
        checkSoon(b, r, its);
    }

    // --- model work, off the request thread ---

    private void refineSoon(Bound b, Requirement r) {
        if (assistant == null || !RequirementSource.BUILTIN.equals(b.source.key())) {
            return;
        }
        List<String> vocabulary = vocabulary(trail.tagsByRequirement(scopeOf(r.projectId()))).stream()
                .map(RequirementDtos.TagCount::tag).toList();
        background.execute(TenantContext.wrap(() -> {
            try {
                RequirementAssistant.Refinement f = assistant.refine(r, vocabulary);
                Requirement now = b.source.get(b.binding, r.key()).orElse(null);
                if (now == null) {
                    return;
                }
                if (f.description() != null && (now.description() == null || now.description().isBlank())) {
                    now = persist(b, now.withContent(now.title(), f.description(),
                            now.priority() == RequirementPriority.NORMAL ? f.priority() : now.priority()));
                } else if (now.priority() == RequirementPriority.NORMAL && f.priority() != RequirementPriority.NORMAL) {
                    now = persist(b, now.withContent(now.title(), now.description(), f.priority()));
                }
                List<RequirementTrailStore.Tag> current = trail.tags(scopeOf(r.projectId()), r.ref());
                if (current.stream().noneMatch(t -> !t.byPerson())) {
                    trail.setTags(scopeOf(r.projectId()), r.ref(), merge(current, tagsOf(f.tags(), false)));
                }
                record(now, "REFINED", "主 Agent 补全了说明和标签", null, null, "system");
            } catch (RuntimeException ex) {
                log.warn("filling in requirement {} failed: {}", r.ref(), ex.getMessage());
                // On the requirement too: the person was told it's being filled in, and nothing else would say it wasn't.
                record(r, "REFINE_FAILED", "主 Agent 没能补全说明，请手动补充",
                        clip(ex.getMessage() == null ? ex.toString() : ex.getMessage(), 200), null, "system");
            }
        }));
    }

    private void checkSoon(Bound b, Requirement r, List<Task> its) {
        if (assistant == null || !hasLead(r.projectId())) {
            String why = "任务都结束了，看一眼产出，确认是否做完";
            record(r, "ASKED", "请你确认做完", why, null, "system");
            persistQuietly(b, r.withNeeds(NeedsYou.CONFIRM_DONE, why));
            return;
        }
        List<String> outputs = its.stream().filter(t -> t.status() == TaskStatus.DONE)
                .map(t -> "### " + t.title() + "\n" + RequirementAssistant.clip(lastReply(t.id()))).toList();
        record(r, "CHECKING", "主 Agent 正在核对是否做完", null, null, "system");
        background.execute(TenantContext.wrap(() -> {
            try {
                RequirementAssistant.Verdict v = assistant.check(r, outputs);
                Requirement now = b.source.get(b.binding, r.key()).orElse(null);
                if (now == null || now.status() != RequirementStatus.DOING) {
                    return;
                }
                if (v.done()) {
                    record(now, "CHECKED", "核对通过", v.summary(), null, "system");
                    persistQuietly(b, now.withStatus(RequirementStatus.DONE));
                } else {
                    record(now, "CHECKED", "核对没通过", v.summary(), null, "system");
                    persistQuietly(b, now.withNeeds(NeedsYou.CONFIRM_DONE, "主 Agent 核对：" + clip(v.summary(), 300)));
                }
            } catch (RuntimeException ex) {
                log.warn("checking requirement {} failed: {}", r.ref(), ex.getMessage());
                record(r, "ASKED", "请你确认做完", "主 Agent 没能核对（" + clip(ex.getMessage(), 120) + "）", null, "system");
                b.source.get(b.binding, r.key()).ifPresent(now -> persistQuietly(b,
                        now.withNeeds(NeedsYou.CONFIRM_DONE, "主 Agent 没能核对，请你看一眼产出确认")));
            }
        }));
    }

    /** Task-driven updates may fail when the far side needs the owner's authorization; the task itself must go on. */
    private void persistQuietly(Bound b, Requirement next) {
        try {
            persist(b, next);
        } catch (RuntimeException e) {
            log.warn("updating requirement {} failed: {}", next.ref(), e.getMessage());
        }
    }

    // --- helpers ---

    private record Bound(RequirementSource source, RequirementSource.SourceBinding binding) {
    }

    private Bound bound(String projectId) {
        return new Bound(source, RequirementSource.SourceBinding.builtin(projectId));
    }

    private boolean externalRequirements() {
        return requirementSettings != null && requirementSettings.external();
    }

    private String externalConnectorName() {
        RequirementSettingsDto s = requirementSettings.get();
        return s.connectorName() == null ? s.connectorId() : s.connectorName();
    }

    private Requirement require(Bound b, String key) {
        String k = key == null ? "" : key.strip();
        return b.source.get(b.binding, k.startsWith("#") ? k.substring(1) : k)
                .orElseThrow(() -> new RequirementNotFoundException(key));
    }

    /** Saves it, and tells the owner's to-do page when what waits on them changed. */
    private Requirement persist(Bound b, Requirement next) {
        Requirement before = b.source.get(b.binding, next.key()).orElse(null);
        Requirement saved = b.source.save(b.binding, next);
        NeedsYou was = before == null ? null : before.needsYou();
        if (events != null && was != saved.needsYou()) {
            events.publishEvent(new NoticeEvents.RequirementNeedsYou(saved.owner(), saved.projectId(), saved.key(),
                    saved.label(), saved.title(), saved.needsYou() == null ? null : lower(saved.needsYou()), saved.needsNote()));
        }
        return saved;
    }

    private Requirement withTags(Requirement r) {
        return r.withTags(names(trail.tags(scopeOf(r.projectId()), r.ref())));
    }

    private Requirement transition(Bound b, Requirement r, RequirementStatus to, String what, String why, String actor) {
        if (!r.status().canMoveTo(to)) {
            throw new IllegalArgumentException(r.label() + " 现在是「" + statusName(lower(r.status())) + "」，不能改成「"
                    + statusName(lower(to)) + "」");
        }
        record(r, "STATUS", (what == null ? "" : what + "：") + statusName(lower(r.status())) + " → " + statusName(lower(to)),
                blankToNull(why), null, actor);
        return persist(b, r.withStatus(to));
    }

    /**
     * A person dragging a card: any column to any other. Moving it is answering it, so a proposal counts as approved
     * and whatever it was waiting on is cleared.
     */
    private Requirement moveByPerson(Bound b, Requirement r, RequirementStatus to, String why, String user) {
        if (hasChildren(b, r)) {
            throw new IllegalArgumentException("父需求的状态由子需求汇总，不能直接移动；请在子需求上操作");
        }
        if (r.status() == to) {
            return r;
        }
        record(r, "STATUS", "手动：" + statusName(lower(r.status())) + " → " + statusName(lower(to)), blankToNull(why), null, user);
        Requirement next = r.approved() ? r : r.approve();
        return persist(b, next.withNeeds(null, null).withStatus(to));
    }

    private void record(Requirement r, String action, String detail, String reason, String taskId, String actor) {
        String eventId = UUID.randomUUID().toString();
        trail.append(new RequirementTrailStore.Event(eventId, scopeOf(r.projectId()), r.ref(), action,
                detail, reason, taskId, actor, Instant.now()));
        // A person's change in a project: its SuperAgent's command queue is told too (agents' own moves are not).
        if (events != null && r.projectId() != null && actor != null && !"system".equals(actor)
                && !actor.startsWith("agent:")) {
            events.publishEvent(new NoticeEvents.RequirementChanged(r.projectId(), r.key(), r.label(), r.title(),
                    action, detail, reason, actor, eventId));
        }
    }

    private RequirementDtos.Card card(Requirement r, List<Task> its, String projectName, boolean writable,
                                      List<Requirement> kids) {
        Task live = its.stream().filter(RequirementService::running).findFirst().orElse(null);
        Task waiting = its.stream().filter(t -> t.status() == TaskStatus.NEEDS_CONFIRMATION).findFirst().orElse(null);
        String activity = live != null ? "正在做：" + live.title()
                : waiting != null ? "任务在等回复：" + waiting.title() : null;
        int done = (int) its.stream().filter(t -> t.status() == TaskStatus.DONE).count();
        int doneKids = (int) kids.stream().filter(k -> k.status() == RequirementStatus.DONE).count();
        int needsYouKids = (int) kids.stream().filter(k -> k.needsYou() != null).count();
        return new RequirementDtos.Card(r.key(), r.label(), r.title(), lower(r.status()), lower(r.priority()), r.tags(),
                r.needsYou() == null ? null : lower(r.needsYou()), r.needsNote(), activity, its.size(), done,
                lower(r.origin()), r.updatedAt(), r.projectId(), projectName, writable,
                r.pagePrd() != null && !r.pagePrd().isBlank(), r.sortOrder(), r.parentRef(), kids.size(), doneKids,
                needsYouKids);
    }

    private static boolean statusAction(String action) {
        return switch (action) {
            case "done", "not-done", "continue", "accept-scope", "reject-scope", "reopen", "park", "resume" -> true;
            default -> action.startsWith("to-");
        };
    }

    /** Waiting on a person first, then by priority, then most recently touched. */
    private static final Comparator<RequirementDtos.Card> BOARD_ORDER = Comparator
            .comparing((RequirementDtos.Card c) -> c.needsYou() == null)
            .thenComparing(c -> RequirementPriority.valueOf(c.priority().toUpperCase(Locale.ROOT)))
            .thenComparingInt(RequirementDtos.Card::sortOrder)
            .thenComparing(RequirementDtos.Card::updatedAt, Comparator.reverseOrder());

    private List<Task> visibleTasks(String projectId, String user, List<String> ids) {
        List<Task> linked = load(ids);
        if (projectId != null) {
            return linked;
        }
        return linked.stream().filter(t -> Objects.equals(t.createdBy(), user)
                || projects != null && projects.visibleThroughProject(ProjectItemKind.TASK, t.id(), user)).toList();
    }

    private List<Task> load(List<String> ids) {
        return ids.stream().map(tasks::findTask).flatMap(Optional::stream)
                .filter(t -> t.status() != TaskStatus.DELETED).toList();
    }

    private static boolean running(Task t) {
        return t.status() == TaskStatus.RUNNING || t.status() == TaskStatus.PENDING || t.status() == TaskStatus.WAITING;
    }

    private static boolean settled(Task t) {
        return t.status() == TaskStatus.DONE || t.status() == TaskStatus.ERROR || t.status() == TaskStatus.STOPPED;
    }

    private String lastReply(String taskId) {
        List<ChatMessage> messages = runs.listMessages(taskId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role() == MessageRole.ASSISTANT && messages.get(i).content() != null) {
                return messages.get(i).content();
            }
        }
        return "（没有留下结果）";
    }

    private boolean hasLead(String projectId) {
        return projectId != null && items != null && !items.items(ProjectItemKind.AGENT, projectId).isEmpty();
    }

    private String owner(String projectId, String user) {
        if (projectId == null || projects == null) {
            return user;
        }
        return projects.projectsOf(user).stream().filter(p -> p.id().equals(projectId)).map(Project::owner)
                .findFirst().orElse(user);
    }

    private void requireMember(String projectId, String user) {
        if (projectId != null && projects != null && !projects.member(projectId, user)) {
            throw new RequirementNotFoundException("（项目 " + projectId + "）");
        }
    }

    /** Reading is also open to someone in one of the project's departments; changing anything still needs membership. */
    private void requireVisible(String projectId, String user) {
        if (projectId != null && projects != null
                && !projects.member(projectId, user) && !projects.visible(projectId, user)) {
            throw new RequirementNotFoundException("（项目 " + projectId + "）");
        }
    }

    private void requireWritable(String projectId, String user) {
        requireMember(projectId, user);
        if (projectId != null && projects != null) {
            projects.requireWritable(projectId, user);
        }
        if (externalRequirements()) {
            throw new IllegalArgumentException("公司需求在外部软件里管理，内置需求已停用");
        }
    }

    /** Writes are off on an archived project. */
    private boolean writable(String projectId) {
        return projectId == null || projects == null || !projects.projectArchived(projectId);
    }

    private String projectName(String projectId, String user) {
        return projectId == null || projects == null ? null : projects.projectsOf(user).stream()
                .filter(p -> p.id().equals(projectId)).map(Project::name).findFirst().orElse(null);
    }

    private boolean admin(String user) {
        return users.findById(user).map(User::isAdmin).orElse(false);
    }

    private static boolean canEdit(Requirement r, String user, boolean writable, boolean admin) {
        return writable && (r.projectId() != null || user.equals(r.owner()) || admin);
    }

    private void requirePoolEditor(Requirement r, String user) {
        if (r.projectId() == null && !user.equals(r.owner()) && !admin(user)) {
            throw new RequirementForbiddenException("只有需求创建人或公司管理员能修改这条需求");
        }
    }

    private static List<RequirementDtos.TagCount> vocabulary(Map<String, List<RequirementTrailStore.Tag>> all) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        all.values().forEach(ts -> ts.forEach(t -> counts.merge(t.tag(), 1, Integer::sum)));
        return counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .map(e -> new RequirementDtos.TagCount(e.getKey(), e.getValue())).toList();
    }

    static List<RequirementTrailStore.Tag> tagsOf(List<String> raw, boolean byPerson) {
        if (raw == null) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String t : raw) {
            String tag = t == null ? "" : t.strip().replaceAll("\\s+", " ").replaceFirst("^#", "");
            if (tag.isEmpty()) {
                continue;
            }
            if (tag.length() > TAG_CHARS) {
                tag = tag.substring(0, TAG_CHARS);
            }
            String lowered = tag.toLowerCase(Locale.ROOT);
            if (seen.stream().noneMatch(s -> s.toLowerCase(Locale.ROOT).equals(lowered))) {
                seen.add(tag);
            }
            if (seen.size() == MAX_TAGS) {
                break;
            }
        }
        return seen.stream().map(s -> new RequirementTrailStore.Tag(s, byPerson)).toList();
    }

    /** {@code current} plus {@code more} (no duplicates), at most {@link #MAX_TAGS}. */
    static List<RequirementTrailStore.Tag> merge(List<RequirementTrailStore.Tag> current, List<RequirementTrailStore.Tag> more) {
        List<RequirementTrailStore.Tag> out = new ArrayList<>(current);
        for (RequirementTrailStore.Tag t : more) {
            if (out.size() >= MAX_TAGS) {
                break;
            }
            if (out.stream().noneMatch(o -> o.tag().equalsIgnoreCase(t.tag()))) {
                out.add(t);
            }
        }
        return out;
    }

    private static List<String> names(List<RequirementTrailStore.Tag> tags) {
        return tags.stream().map(RequirementTrailStore.Tag::tag).toList();
    }

    private static String tagLine(List<RequirementDtos.TagCount> tags) {
        return String.join("、", tags.stream().limit(30).map(t -> t.tag() + "(" + t.count() + ")").toList());
    }

    private String actorName(String actor) {
        if (actor == null || "system".equals(actor)) {
            return "SuperAgent";
        }
        if (actor.startsWith("agent:")) {
            return agents.find(actor.substring(6)).map(a -> a.name()).orElse("Agent");
        }
        return personName(actor);
    }

    private String personName(String userId) {
        return userId == null ? null : users.findById(userId)
                .map(u -> u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName()).orElse(userId);
    }

    private static String title(String raw) {
        String t = raw == null ? "" : raw.strip();
        if (t.isEmpty()) {
            throw new IllegalArgumentException("写一句话说要做什么");
        }
        return t.length() > 500 ? t.substring(0, 500) : t;
    }

    private static RequirementPriority priority(String raw, RequirementPriority fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "high", "高", "p0" -> RequirementPriority.HIGH;
            case "low", "低", "p2" -> RequirementPriority.LOW;
            case "normal", "medium", "中", "p1" -> RequirementPriority.NORMAL;
            default -> throw new IllegalArgumentException("优先级只能是 high / normal / low");
        };
    }

    private static RequirementStatus parseStatus(String raw) {
        return switch (raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT)) {
            case "todo" -> RequirementStatus.TODO;
            case "doing" -> RequirementStatus.DOING;
            case "done" -> RequirementStatus.DONE;
            case "parked" -> RequirementStatus.PARKED;
            default -> throw new IllegalArgumentException("status 只能是 todo / doing / done / parked");
        };
    }

    private static String changedFields(RequirementDtos.Update u) {
        List<String> what = new ArrayList<>();
        if (u.title() != null) {
            what.add("标题");
        }
        if (u.description() != null) {
            what.add("说明");
        }
        if (u.priority() != null) {
            what.add("优先级");
        }
        if (u.pagePrd() != null) {
            what.add("页面 PRD");
        }
        if (u.sortOrder() != null) {
            what.add("顺序");
        }
        return "改了" + String.join("、", what);
    }

    static String statusName(String status) {
        return switch (status) {
            case "todo" -> "待做";
            case "doing" -> "进行中";
            case "done" -> "完成";
            case "parked" -> "搁置";
            default -> status;
        };
    }

    static String needsName(String needs) {
        return switch (needs) {
            case "approve" -> "待批准";
            case "confirm_done" -> "请你确认做完";
            case "stuck" -> "卡住了";
            case "scope_change" -> "改范围";
            default -> needs;
        };
    }

    private static void need(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /** Blank means there is none; anything over the limit is refused before it reaches the row. */
    private static String pagePrd(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String html = raw.strip();
        int bytes = html.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > MAX_PAGE_PRD_BYTES) {
            throw new IllegalArgumentException("页面 PRD 有 " + bytes + " 字节，超过上限 64KB（" + MAX_PAGE_PRD_BYTES
                    + " 字节），请删减后再保存");
        }
        return html;
    }

    private static String clip(String s, int n) {
        return s == null ? "" : s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
