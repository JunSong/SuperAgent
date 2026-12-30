package com.superagent.requirement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.requirement.RequirementDtos;
import com.superagent.api.settings.RequirementSettingsDto;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.requirement.NeedsYou;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskSource;
import com.superagent.core.task.TaskStatus;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.RequirementSettingsService;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.storage.jdbc.PgTestDb;
import com.superagent.storage.jdbc.PgRequirementStore;
import com.superagent.storage.jdbc.PgRequirementTrailStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A requirement's life: written, approved, done through tasks, checked; tags; one company never sees another's. */
class RequirementServiceTest {

    private final Map<String, Task> taskRows = new HashMap<>();
    private RequirementService service;
    private JdbcTemplate jdbc;
    private UserStore users;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        jdbc = PgTestDb.fresh("req");
        PgRequirementStore store = new PgRequirementStore(jdbc);
        TaskStore tasks = mock(TaskStore.class);
        when(tasks.findTask(anyString())).thenAnswer(i -> Optional.ofNullable(taskRows.get(i.<String>getArgument(0))));
        ChatStore runs = mock(ChatStore.class);
        when(runs.listMessages(anyString())).thenReturn(List.of());
        ProjectItemStore items = mock(ProjectItemStore.class); // no lead agent: a person confirms it's done
        when(items.items(org.mockito.ArgumentMatchers.any(), anyString())).thenReturn(List.of());
        users = mock(UserStore.class);
        service = new RequirementService(new BuiltinRequirementSource(store), store,
                new PgRequirementTrailStore(jdbc), tasks, runs, items, users, mock(AgentStore.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Requirement write(String project, String title, boolean proposed, List<String> tags) {
        return service.create(project, "ada", proposed ? "agent:a1" : "ada", new RequirementDtos.Create(title, null, null, null, tags),
                proposed ? RequirementOrigin.PROPOSAL : RequirementOrigin.MANUAL, proposed);
    }

    private void task(String id, TaskStatus status) {
        taskRows.put(id, new Task(id, "做 " + id, "", TaskSource.WEB_CHAT, null, null, "general", status, 0, BigDecimal.ONE,
                null, AgentType.CLAUDE, null, "ada", status == TaskStatus.ERROR ? "boom" : null, Instant.now(), null, null,
                Instant.now(), null));
        service.onTaskStatus(new NoticeEvents.TaskStatusChanged(id, "ada", "t", "web_chat", status.name().toLowerCase(),
                null, null, null, false));
    }

    @Test
    void whenRequirementsLiveInAnExternalPlatformTheBuiltInBoardIsOff() {
        RequirementSettingsService settings = mock(RequirementSettingsService.class);
        when(settings.external()).thenReturn(true);
        when(settings.get()).thenReturn(new RequirementSettingsDto("external", "jira-cloud-default", "Jira Cloud"));
        service.setRequirementSettings(settings);
        var tools = new RequirementMcpTools(service);
        tools.setRequirementSettings(settings);
        var grant = new McpGrants.Grant("unused", McpGrants.Kind.CHAT, "ada", null, "a1", "s1", null, null);

        RequirementDtos.Board board = service.board("p1", "ada");
        assertThat(board.mode()).isEqualTo("external");
        assertThat(board.connectorName()).isEqualTo("Jira Cloud");
        assertThat(board.cards()).isEmpty();
        assertThat(board.writable()).isFalse();
        assertThat(tools.offeredTo(grant)).isFalse();
        assertThat(service.forAgent("a1", "ada")).hasValueSatisfying(p -> assertThat(p).contains("Jira Cloud").contains("MCP"));
        assertThatThrownBy(() -> write("p1", "不能建", false, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("外部软件");
    }

    @Test
    void orderWithinAPriorityFollowsSortOrder() {
        var projects = mock(ProjectAccess.class);
        when(projects.member("p1", "ada")).thenReturn(true);
        service.setProjects(projects);

        write("p1", "一", false, List.of());
        write("p1", "二", false, List.of());
        service.update("p1", "#1", "ada", "ada", new RequirementDtos.Update(null, null, null, null, null, 1));
        service.update("p1", "#2", "ada", "ada", new RequirementDtos.Update(null, null, null, null, null, 5));
        assertThat(service.board("p1", "ada").cards()).extracting(RequirementDtos.Card::key)
                .containsExactly("1", "2");

        service.update("p1", "#2", "ada", "ada", new RequirementDtos.Update(null, null, null, null, null, 0));
        assertThat(service.board("p1", "ada").cards()).extracting(RequirementDtos.Card::key)
                .containsExactly("2", "1");
    }

    @Test
    void poolUsesItsOwnCompanyNumberingAndPermissions() {
        var projects = mock(ProjectAccess.class);
        when(projects.member("p1", "ada")).thenReturn(true);
        when(projects.member("p2", "ada")).thenReturn(true);
        service.setProjects(projects);

        assertThat(write(null, "池内第一条", false, List.of("计划")).label()).isEqualTo("#1");
        assertThat(write("p1", "项目一", false, List.of()).label()).isEqualTo("#1");
        assertThat(write("p2", "项目二", false, List.of()).label()).isEqualTo("#1");
        assertThat(write(null, "池内第二条", false, List.of()).label()).isEqualTo("#2");
        assertThat(service.board(null, "bob").cards()).hasSize(2).allMatch(c -> c.projectId() == null && !c.writable());
        assertThatThrownBy(() -> service.board("p1", "bob")).isInstanceOf(RequirementNotFoundException.class);

        var change = new RequirementDtos.Update("已编辑", null, null, null, null);
        assertThatThrownBy(() -> service.update(null, "#1", "bob", "bob", change))
                .isInstanceOf(RequirementForbiddenException.class);
        service.update(null, "#1", "ada", "ada", change);
        User admin = mock(User.class);
        when(admin.isAdmin()).thenReturn(true);
        when(users.findById("admin")).thenReturn(Optional.of(admin));
        service.update(null, "#2", "admin", "admin", change);

        TenantContext.run("other", () -> {
            assertThat(service.board(null, "ada").cards()).isEmpty();
            assertThat(write(null, "另一家公司", false, List.of()).label()).isEqualTo("#1");
        });
    }

    @Test
    void mcpCreatesInThePoolAndTaskDetailsFollowTaskVisibility() {
        var projects = mock(ProjectAccess.class);
        when(projects.projectOfAgent("a1")).thenReturn(Optional.of("p1"));
        var tools = new RequirementMcpTools(service);
        tools.setProjects(projects);
        var grant = new McpGrants.Grant("unused", McpGrants.Kind.CHAT, "ada", null, "a1", null, null, null);
        var create = new ObjectMapper().createObjectNode().put("title", "池内需求");
        create.put("description", "## 目标\n记一条。");
        assertThatThrownBy(() -> tools.call(grant, "requirement_create", create))
                .hasMessageContaining("缺少小节");
        create.remove("description"); // A title alone is accepted; a supplied description must have all six sections.
        assertThat(tools.call(grant, "requirement_create", create).error()).isFalse();

        service.link("t1", "", "#1", "ada");
        task("t1", TaskStatus.RUNNING);
        assertThat(service.detail(null, "#1", "ada").tasks()).hasSize(1);
        var other = service.detail(null, "#1", "bob");
        assertThat(other.tasks()).isEmpty();
        assertThat(other.card().activity()).isNull();
        assertThat(other.events()).noneMatch(e -> e.taskId() != null);
        assertThat(service.board("p1", "ada").cards()).isEmpty();
    }


    @Test
    void anOrdinaryAgentChatGetsRequirementToolsAndCreatesIntoThePool() {
        var projects = mock(ProjectAccess.class);
        when(projects.projectOfAgent("a1")).thenReturn(Optional.empty());
        var tools = new RequirementMcpTools(service);
        tools.setProjects(projects);
        var grant = new McpGrants.Grant("unused", McpGrants.Kind.CHAT, "ada", null, "a1", "s1", null, null);

        assertThat(tools.offeredTo(grant)).isTrue();
        assertThat(tools.tools()).anyMatch(t -> "requirement_create".equals(t.path("name").asText()));
        var create = new ObjectMapper().createObjectNode().put("title", "聊出来的需求");
        assertThat(tools.call(grant, "requirement_create", create).error()).isFalse();
        RequirementDtos.Detail d = service.detail(null, "#1", "ada");
        assertThat(d.card().title()).isEqualTo("聊出来的需求");
        assertThat(d.card().projectId()).isNull();
        assertThat(d.card().needsYou()).isNull();

        var proposed = new ObjectMapper().createObjectNode().put("title", "提议的需求").put("proposed", true);
        assertThat(tools.call(grant, "requirement_create", proposed).error()).isFalse();
        assertThat(service.detail(null, "#2", "ada").card().needsYou()).isEqualTo("approve");

        // A task run gets them only when the task is in a project (an unprojected task can't change requirements).
        var looseTask = new McpGrants.Grant("t1", McpGrants.Kind.TASK, "ada", "task-x", null, null, null, null);
        assertThat(tools.offeredTo(looseTask)).isFalse();
        when(projects.projectOfTask("task-y")).thenReturn(Optional.of("p1"));
        var projectTask = new McpGrants.Grant("t2", McpGrants.Kind.TASK, "ada", "task-y", null, null, null, null);
        assertThat(tools.offeredTo(projectTask)).isTrue();
    }

    @Test
    void aRequirementIsDoneThroughItsTasksAndOnlyMovesTheWayItMay() {
        Requirement r = write("p1", "给公开 API 加上限流", false, List.of());
        assertThat(r.label()).isEqualTo("#1");
        assertThat(r.approved()).isTrue();
        assertThat(write("p1", "第二条", false, List.of()).label()).isEqualTo("#2");
        assertThat(write("p2", "别的项目", false, List.of()).label()).isEqualTo("#1"); // numbers are per project

        assertThatThrownBy(() -> service.act("p1", "#1", "ada", "done", null)).hasMessageContaining("进行中");
        assertThat(service.link("t1", "p1", "#1", "ada")).isEmpty();
        assertThat(service.detail("p1", "1", "ada").card().status()).isEqualTo("doing");
        assertThat(service.labelsOf("t1")).containsExactly("#1");
        task("t1", TaskStatus.RUNNING);
        assertThat(service.board("p1", "ada").cards().get(0).activity()).isEqualTo("正在做：做 t1");
        task("t1", TaskStatus.DONE); // all its tasks are over and no lead agent checks: a person confirms
        RequirementDtos.Card card = service.detail("p1", "#1", "ada").card();
        assertThat(card.needsYou()).isEqualTo("confirm_done");
        assertThat(card.tasksDone()).isEqualTo(1);

        service.act("p1", "#1", "ada", "done", null);
        assertThat(service.detail("p1", "#1", "ada").card().status()).isEqualTo("done");
        assertThatThrownBy(() -> service.transitionAsAgent("p1", "#2", "ada", "agent:a1", "done", " "))
                .hasMessageContaining("核对结论");
        service.act("p1", "#1", "ada", "reopen", "还缺文档");
        assertThat(service.detail("p1", "#1", "ada").events()).extracting(RequirementDtos.Event::action)
                .startsWith("STATUS", "DONE");

        // A failing task leaves it stuck, for a person to say how to go on.
        service.link("t2", "p1", "#1", "ada");
        task("t2", TaskStatus.ERROR);
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isEqualTo("stuck");

        TenantContext.run("beta", () -> assertThat(service.board("p1", "bob").cards()).isEmpty());
    }

    @Test
    void aStuckRequirementsScopeChangeIsProposedAndOnlyThePersonAcceptsOrKeepsIt() {
        service.setScopeProposals(new com.superagent.storage.jdbc.PgRequirementScopeProposalStore(jdbc));
        write("p1", "给公开 API 加上限流", false, List.of());
        service.link("t1", "p1", "#1", "ada");
        task("t1", TaskStatus.ERROR);
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isEqualTo("stuck");

        assertThatThrownBy(() -> service.proposeScope("p1", "#1", "ada", "system", null, " ", "范围太大"))
                .hasMessageContaining("新的说明");
        Requirement proposed = service.proposeScope("p1", "#1", "ada", "system", "第一期：先限流读接口",
                "## 目标\n只给读接口加限流。", "任务因范围太大失败，先做第一部分");
        assertThat(proposed.needsYou()).isEqualTo(NeedsYou.SCOPE_CHANGE);
        RequirementDtos.Detail detail = service.detail("p1", "#1", "ada");
        assertThat(detail.card().needsYou()).isEqualTo("scope_change");
        assertThat(detail.scopeProposal().title()).isEqualTo("第一期：先限流读接口");
        assertThat(detail.scopeProposal().description()).contains("只给读接口加限流");
        assertThat(detail.scopeProposal().reason()).contains("范围太大");
        assertThatThrownBy(() -> service.proposeScope("p1", "#1", "ada", "system", "又改", "又改说明", "再改"))
                .hasMessageContaining("已经评估过改范围");

        // Keeping the current scope puts it back to stuck with the "go on / park" choices.
        service.act("p1", "#1", "ada", "reject-scope", "先不改");
        RequirementDtos.Detail kept = service.detail("p1", "#1", "ada");
        assertThat(kept.card().needsYou()).isEqualTo("stuck");
        assertThat(kept.card().title()).isEqualTo("给公开 API 加上限流");
        assertThat(kept.scopeProposal()).isNull();
        assertThat(kept.events()).extracting(RequirementDtos.Event::action).contains("SCOPE_PROPOSED", "SCOPE_KEPT");

        // Accepting applies the new scope and sends it back to to-do so it is planned again.
        write("p1", "第二条", false, List.of());
        service.link("t2", "p1", "#2", "ada");
        task("t2", TaskStatus.ERROR);
        service.proposeScope("p1", "#2", "ada", "system", "缩小后的第二条", "## 目标\n只做第一部分。", "说明太宽");
        service.act("p1", "#2", "ada", "accept-scope", "按这个来");
        RequirementDtos.Detail accepted = service.detail("p1", "#2", "ada");
        assertThat(accepted.card().title()).isEqualTo("缩小后的第二条");
        assertThat(accepted.description()).contains("只做第一部分");
        assertThat(accepted.card().status()).isEqualTo("todo");
        assertThat(accepted.card().needsYou()).isNull();
        assertThat(accepted.scopeProposal()).isNull();
        assertThat(accepted.events()).extracting(RequirementDtos.Event::action).contains("SCOPE_CHANGED");

        // A requirement that isn't stuck can't get a scope proposal; a reviewed one isn't reviewed again.
        write("p1", "正常需求", false, List.of());
        assertThatThrownBy(() -> service.proposeScope("p1", "#3", "ada", "system", null, "新说明", "原因"))
                .hasMessageContaining("卡住");
        service.noteScopeChecked("p1", "#1", "system", "保持原范围");
        assertThatThrownBy(() -> service.act("p1", "#1", "ada", "accept-scope", null))
                .hasMessageContaining("不在等你确认改范围");
    }

    @Test
    void anAgentsProposalWaitsForAPersonAndTagsStayTidy() {
        Requirement proposal = write("p1", "补充审计日志分页", true, List.of("技术债", " #技术债 ", "a".repeat(40)));
        assertThat(proposal.needsYou()).isEqualTo(NeedsYou.APPROVE);
        assertThat(proposal.tags()).containsExactly("技术债", "a".repeat(32));
        assertThatThrownBy(() -> service.check("p1", "#1")).hasMessageContaining("还没被批准");

        service.act("p1", "#1", "ada", "approve", null);
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isNull();

        // A person's tags replace the person-set ones; what the agent added and the person kept stays the agent's.
        service.update("p1", "#1", "ada", "ada", new RequirementDtos.Update(null, null, null, "high", List.of("技术债", "Q4")));
        service.update("p1", "#1", "ada", "agent:a1", new RequirementDtos.Update(null, null, null, null, List.of("审计")));
        assertThat(service.detail("p1", "#1", "ada").card().tags()).containsExactly("技术债", "Q4", "审计");
        assertThat(service.board("p1", "ada").tags()).extracting(RequirementDtos.TagCount::tag).contains("Q4");

        write("p1", "多余的提议", true, List.of());
        service.act("p1", "#2", "ada", "reject", "不做");
        assertThat(service.board("p1", "ada").cards()).extracting(RequirementDtos.Card::key).containsExactly("1");
        assertThat(service.board("p1", "ada").cards().get(0).priority()).isEqualTo("high");
        assertThat(RequirementStatus.PARKED.canMoveTo(RequirementStatus.DOING)).isFalse();

        // A person drags a card anywhere; dragging a proposal is approving it. Deleting takes it off the board.
        write("p1", "拖过去的提议", true, List.of());
        service.act("p1", "#3", "ada", "to-done", null);
        RequirementDtos.Card dragged = service.detail("p1", "#3", "ada").card();
        assertThat(dragged.status()).isEqualTo("done");
        assertThat(dragged.needsYou()).isNull();
        service.act("p1", "#3", "ada", "to-todo", null);
        assertThat(service.detail("p1", "#3", "ada").card().status()).isEqualTo("todo");
        service.act("p1", "#3", "ada", "delete", null);
        assertThat(service.board("p1", "ada").cards()).extracting(RequirementDtos.Card::key).containsExactly("1");
    }

    @Test
    void aProjectRequirementIsConfirmedByItsOwnerAndMembersOnlyEditIt() {
        var projects = mock(ProjectAccess.class);
        when(projects.member("p1", "ada")).thenReturn(true);
        when(projects.member("p1", "bob")).thenReturn(true);
        when(projects.owns("p1", "bob")).thenReturn(true);
        service.setProjects(projects);
        service.setScopeProposals(new com.superagent.storage.jdbc.PgRequirementScopeProposalStore(jdbc));
        java.util.List<String> audited = new java.util.ArrayList<>();
        service.setAudit((actor, action, type, id, name, detail) -> audited.add(actor + "|" + action + "|" + id));

        // Approving a proposal, keeping or changing its scope, and confirming it done are the owner's answers.
        write("p1", "补充分页", true, List.of());
        assertThatThrownBy(() -> service.act("p1", "#1", "ada", "approve", null))
                .isInstanceOf(RequirementForbiddenException.class)
                .hasMessageContaining("项目负责人");
        service.act("p1", "#1", "bob", "approve", "可以");
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isNull();

        write("p1", "给公开 API 加上限流", false, List.of());
        service.link("t1", "p1", "#2", "ada");
        task("t1", TaskStatus.ERROR);
        service.proposeScope("p1", "#2", "ada", "system", "第一期：先限流读接口", "## 目标\n只给读接口加限流。", "范围太大");
        assertThatThrownBy(() -> service.act("p1", "#2", "ada", "accept-scope", null))
                .isInstanceOf(RequirementForbiddenException.class);
        assertThatThrownBy(() -> service.act("p1", "#2", "ada", "to-todo", null))
                .isInstanceOf(RequirementForbiddenException.class); // dragging answers the scope question too
        service.act("p1", "#2", "bob", "accept-scope", "按这个来");

        write("p1", "第三条", false, List.of());
        service.link("t2", "p1", "#3", "ada");
        task("t2", TaskStatus.DONE);
        assertThat(service.detail("p1", "#3", "ada").card().needsYou()).isEqualTo("confirm_done");
        assertThatThrownBy(() -> service.act("p1", "#3", "ada", "done", null))
                .isInstanceOf(RequirementForbiddenException.class);
        service.act("p1", "#3", "bob", "done", "完成了");

        assertThat(audited).contains(
                "bob|requirement.approve|1",
                "bob|requirement.scope.accept|2",
                "bob|requirement.done|3");
        assertThat(audited).noneMatch(s -> s.startsWith("ada|"));

        // Members still edit the requirement itself: description, priority, tags.
        service.update("p1", "#1", "bob", "ada", new RequirementDtos.Update(null, null, null, "high", List.of("Q4")));
        RequirementDtos.Detail edited = service.detail("p1", "#1", "ada");
        assertThat(edited.card().priority()).isEqualTo("high");
        assertThat(edited.card().tags()).contains("Q4");
    }

    @Test
    void aTaskServesSeveralRequirementsInTheOrderLinked() throws Exception {
        write("p1", "第一条", false, List.of());
        write("p1", "第二条", false, List.of());
        service.link("t1", "p1", "#2", "ada");
        Thread.sleep(3); // a distinct created_at, so the order is the linking order and not the keys'
        service.link("t1", "p1", "#1", "ada");

        assertThat(service.labelsOf("t1")).containsExactly("#2", "#1");
        assertThat(service.titlesOf("t1")).containsExactly("第二条", "第一条");
        assertThat(service.linksOf("t1")).containsExactly("p1|2", "p1|1");
        assertThat(service.detail("p1", "#1", "ada").card().status()).isEqualTo("doing");
        assertThat(service.detail("p1", "#2", "ada").card().status()).isEqualTo("doing");

        // Linking the same one again keeps a single row.
        service.link("t1", "p1", "#1", "ada");
        assertThat(service.labelsOf("t1")).containsExactly("#2", "#1");

        // Finishing the task settles each of them.
        task("t1", TaskStatus.DONE);
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isEqualTo("confirm_done");
        assertThat(service.detail("p1", "#2", "ada").card().needsYou()).isEqualTo("confirm_done");
    }

    @Test
    void oneTaskCanServeAPoolRequirementAndAProjectRequirement() {
        write(null, "池内需求", false, List.of());
        write("p1", "项目需求", false, List.of());
        service.link("t1", "", "#1", "ada");
        service.link("t1", "p1", "#1", "ada");
        assertThat(service.linksOf("t1")).containsExactlyInAnyOrder("|1", "p1|1");
    }


    @Test
    void pagePrdIsSavedShownOnDetailAndMarkedOnTheBoard() {
        Requirement plain = write("p1", "没有页面预览", false, List.of());
        Requirement withPage = service.create("p1", "ada", "ada",
                new RequirementDtos.Create("有页面预览", null, "<section>hi</section>", null, List.of()),
                RequirementOrigin.MANUAL, false);

        RequirementDtos.Detail d = service.detail("p1", withPage.label(), "ada");
        assertThat(d.pagePrd()).isEqualTo("<section>hi</section>");
        assertThat(d.card().hasPagePrd()).isTrue();
        assertThat(service.detail("p1", plain.label(), "ada").card().hasPagePrd()).isFalse();
        // The board carries the marker, never the HTML.
        assertThat(service.board("p1", "ada").cards()).filteredOn(c -> c.key().equals(withPage.key()))
                .singleElement().satisfies(c -> assertThat(c.hasPagePrd()).isTrue());
    }

    @Test
    void pagePrdChangesOnItsOwnAndTooLargeIsRefused() {
        Requirement r = write(null, "页面 PRD 需求", false, List.of());
        service.update(null, r.label(), "ada", "ada", new RequirementDtos.Update(null, null, "<p>v1</p>", null, null));
        RequirementDtos.Detail d = service.detail(null, r.label(), "ada");
        assertThat(d.pagePrd()).isEqualTo("<p>v1</p>");
        assertThat(d.card().title()).isEqualTo("页面 PRD 需求");
        assertThat(d.description()).isNull();

        String tooBig = "<div>" + "x".repeat(RequirementService.MAX_PAGE_PRD_BYTES) + "</div>";
        assertThatThrownBy(() -> service.update(null, r.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, tooBig, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("64KB");
        assertThat(service.detail(null, r.label(), "ada").pagePrd()).isEqualTo("<p>v1</p>");

        // Only the creator (or an admin) may change it, and a blank value clears it.
        assertThatThrownBy(() -> service.update(null, r.label(), "bob", "bob",
                new RequirementDtos.Update(null, null, "<p>not mine</p>", null, null)))
                .isInstanceOf(RequirementForbiddenException.class);
        service.update(null, r.label(), "ada", "ada", new RequirementDtos.Update(null, null, "", null, null));
        assertThat(service.detail(null, r.label(), "ada").pagePrd()).isNull();
        assertThat(service.detail(null, r.label(), "ada").card().hasPagePrd()).isFalse();
    }

    @Test
    void theMcpToolsCarryThePagePrdAndRefuseOneOverTheLimit() {
        var tools = new RequirementMcpTools(service);
        var grant = new McpGrants.Grant("unused", McpGrants.Kind.CHAT, "ada", null, "a1", null, null, null);
        ObjectMapper json = new ObjectMapper();

        tools.call(grant, "requirement_create", json.createObjectNode().put("title", "页面").put("page_prd", "<div>x</div>"));
        assertThat(service.detail(null, "#1", "ada").pagePrd()).isEqualTo("<div>x</div>");

        tools.call(grant, "requirement_update", json.createObjectNode().put("key", "#1").put("page_prd", "<div>y</div>"));
        assertThat(service.detail(null, "#1", "ada").pagePrd()).isEqualTo("<div>y</div>");

        String tooBig = "x".repeat(RequirementService.MAX_PAGE_PRD_BYTES + 1);
        assertThatThrownBy(() -> tools.call(grant, "requirement_update",
                json.createObjectNode().put("key", "#1").put("page_prd", tooBig)))
                .isInstanceOf(com.superagent.runtime.mcp.McpToolException.class).hasMessageContaining("64KB");
    }


    @Test
    void anotherCompanyDoesNotSeeTheLinks() {
        write("p1", "隔离", false, List.of());
        service.link("t1", "p1", "#1", "ada");
        assertThat(service.labelsOf("t1")).containsExactly("#1");
        TenantContext.run("other", () -> assertThat(service.labelsOf("t1")).isEmpty());
    }
}
