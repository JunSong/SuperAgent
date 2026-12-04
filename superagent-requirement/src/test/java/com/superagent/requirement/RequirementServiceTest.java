package com.superagent.requirement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.requirement.RequirementDtos;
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
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.storage.jdbc.MysqlRequirementStore;
import com.superagent.storage.jdbc.MysqlRequirementTrailStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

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
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:req-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        MysqlRequirementStore store = new MysqlRequirementStore(jdbc);
        TaskStore tasks = mock(TaskStore.class);
        when(tasks.findTask(anyString())).thenAnswer(i -> Optional.ofNullable(taskRows.get(i.<String>getArgument(0))));
        ChatStore runs = mock(ChatStore.class);
        when(runs.listMessages(anyString())).thenReturn(List.of());
        ProjectItemStore items = mock(ProjectItemStore.class); // no lead agent: a person confirms it's done
        when(items.items(org.mockito.ArgumentMatchers.any(), anyString())).thenReturn(List.of());
        users = mock(UserStore.class);
        service = new RequirementService(new RequirementSources(List.of(new BuiltinRequirementSource(store))), store,
                new MysqlRequirementTrailStore(jdbc), tasks, runs, items, users, mock(AgentStore.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Requirement write(String project, String title, boolean proposed, List<String> tags) {
        return service.create(project, "ada", proposed ? "agent:a1" : "ada", new RequirementDtos.Create(title, null, null, tags),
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

        var change = new RequirementDtos.Update("已编辑", null, null, null);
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
        tools.call(grant, "requirement_create", new ObjectMapper().createObjectNode().put("title", "池内需求"));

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
    void upgradingExistingTablesPreservesProjectNumbersAndTrail() {
        write("p1", "旧需求", false, List.of("旧标签"));
        service.link("t1", "p1", "#1", "ada");

        jdbc.execute("ALTER TABLE requirement DROP COLUMN project_id");
        for (String table : List.of("requirement", "requirement_task", "requirement_tag", "requirement_event")) {
            jdbc.execute("ALTER TABLE " + table + " RENAME COLUMN scope_id TO project_id");
        }

        MysqlRequirementStore migrated = new MysqlRequirementStore(jdbc);
        new MysqlRequirementStore(jdbc);
        MysqlRequirementTrailStore trail = new MysqlRequirementTrailStore(jdbc);
        new MysqlRequirementTrailStore(jdbc);
        assertThat(migrated.find("p1", "#1")).hasValueSatisfying(r -> assertThat(r.projectId()).isEqualTo("p1"));
        assertThat(write("p1", "迁移后的需求", false, List.of()).label()).isEqualTo("#2");
        assertThat(trail.tasks("p1", "builtin:1")).containsExactly("t1");
        assertThat(trail.tags("p1", "builtin:1")).hasSize(1);
        assertThat(trail.events("p1", "builtin:1")).hasSize(2);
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
    void anAgentsProposalWaitsForAPersonAndTagsStayTidy() {
        Requirement proposal = write("p1", "补充审计日志分页", true, List.of("技术债", " #技术债 ", "a".repeat(40)));
        assertThat(proposal.needsYou()).isEqualTo(NeedsYou.APPROVE);
        assertThat(proposal.tags()).containsExactly("技术债", "a".repeat(32));
        assertThatThrownBy(() -> service.check("p1", "#1")).hasMessageContaining("还没被批准");

        service.act("p1", "#1", "ada", "approve", null);
        assertThat(service.detail("p1", "#1", "ada").card().needsYou()).isNull();

        // A person's tags replace the person-set ones; what the agent added and the person kept stays the agent's.
        service.update("p1", "#1", "ada", "ada", new RequirementDtos.Update(null, null, "high", List.of("技术债", "Q4")));
        service.update("p1", "#1", "ada", "agent:a1", new RequirementDtos.Update(null, null, null, List.of("审计")));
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
    void aLinkFromBeforeTasksCouldServeSeveralRequirementsStillReads() {
        jdbc.execute("DROP TABLE requirement_task");
        jdbc.execute("CREATE TABLE requirement_task (company_id VARCHAR(64) NOT NULL, task_id VARCHAR(64) NOT NULL,"
                + " scope_id VARCHAR(64) NOT NULL, req_ref VARCHAR(255) NOT NULL, created_at DATETIME(3) NOT NULL,"
                + " PRIMARY KEY (company_id, task_id))");
        jdbc.update("INSERT INTO requirement_task VALUES (?, ?, ?, ?, ?)", "acme", "t1", "p1", "builtin:1",
                java.sql.Timestamp.from(Instant.now()));

        MysqlRequirementTrailStore trail = new MysqlRequirementTrailStore(jdbc); // upgrades the key in place
        assertThat(trail.requirementsOf("t1")).extracting(l -> l.ref()).containsExactly("builtin:1");
        trail.linkTask("t1", "p1", "builtin:2");
        assertThat(trail.requirementsOf("t1")).extracting(l -> l.ref()).containsExactly("builtin:1", "builtin:2");
    }

    @Test
    void anotherCompanyDoesNotSeeTheLinks() {
        write("p1", "隔离", false, List.of());
        service.link("t1", "p1", "#1", "ada");
        assertThat(service.labelsOf("t1")).containsExactly("#1");
        TenantContext.run("other", () -> assertThat(service.labelsOf("t1")).isEmpty());
    }
}
