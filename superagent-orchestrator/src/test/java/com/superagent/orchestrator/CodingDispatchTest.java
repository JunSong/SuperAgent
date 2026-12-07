package com.superagent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.agent.SuperAgentWork;
import com.superagent.core.agent.SuperAgentWorkStore;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.Task;
import com.superagent.core.task.TaskStore;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.task.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The SuperAgent hands coding work to a project's lead: on the project's repositories only, and never past the user. */
class CodingDispatchTest {

    private static final String MONO = "https://git.example/acme/mono.git";
    private final ProjectAccess projects = mock(ProjectAccess.class);

    private void leadOf(ProjectRepo... repos) {
        when(projects.projectOfAgent("lead")).thenReturn(Optional.of("p1"));
        when(projects.member("p1", "ada")).thenReturn(true);
        when(projects.reposOfAgent("lead")).thenReturn(List.of(repos));
    }

    private static ProjectRepo repo(String name, String location, String branch, String delivery) {
        return new ProjectRepo(name, "p1", name, location, branch, delivery, null, 0, Instant.now(), Instant.now());
    }

    private CodeSpec resolve(String kind, CodeSpec asked) {
        return CodeSpec.forMember(projects, "ada", "lead", kind, k -> "coding".equals(k), asked);
    }

    @Test
    void theOnlyRepositoryOfTheProjectIsTakenWithItsBranchAndDelivery() {
        leadOf(repo("mono", MONO, "develop", "pr"));
        assertThat(resolve("coding", CodeSpec.NONE)).isEqualTo(new CodeSpec(MONO, "develop", "pr"));
        // Named or located, a trailing slash or .git aside; what was asked for wins over the project's defaults.
        assertThat(resolve("coding", new CodeSpec("mono", "main", null))).isEqualTo(new CodeSpec(MONO, "main", "pr"));
        assertThat(resolve("coding", new CodeSpec("https://git.example/acme/mono/", null, null)).repo()).isEqualTo(MONO);
        // Where it runs, if said, goes with it whatever the kind.
        assertThat(resolve("coding", new CodeSpec(null, null, null, "my_computer")).runOn()).isEqualTo("my_computer");
        assertThat(resolve("general", new CodeSpec(null, null, null, "my_computer")).runOn()).isEqualTo("my_computer");
    }

    @Test
    void aLocalRepositoryStartsFromTheBranchItHasCheckedOutNotTheOneOnRecord() {
        // A task made in chat must not inherit a branch from what the project remembers: the local checkout decides.
        leadOf(repo("api", "/code/api", "main", "merge"));
        assertThat(resolve("coding", CodeSpec.NONE)).isEqualTo(new CodeSpec("/code/api", null, "merge"));
        // Asked for, it is used as given; a remote repository has no checkout here, so its registered default stands.
        assertThat(resolve("coding", new CodeSpec(null, "dev-8", null)).branch()).isEqualTo("dev-8");
        leadOf(repo("mono", MONO, "develop", "pr"));
        assertThat(resolve("coding", CodeSpec.NONE).branch()).isEqualTo("develop");
    }

    @Test
    void severalRepositoriesNeedAChoiceAndOnlyTheProjectsOwnWillDo() {
        leadOf(repo("api", "/code/api", null, "merge"), repo("web", "/code/web", null, "merge"));
        assertThatThrownBy(() -> resolve("coding", CodeSpec.NONE)).hasMessageContaining("/code/api").hasMessageContaining("/code/web");
        assertThatThrownBy(() -> resolve("coding", new CodeSpec("/code/other", null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有登记");
        assertThatThrownBy(() -> resolve("worktype", new CodeSpec("/code/other", null, null))).hasMessageContaining("没有登记");
        leadOf();
        assertThatThrownBy(() -> resolve("coding", CodeSpec.NONE)).hasMessageContaining("还没有登记仓库");
    }

    @Test
    void anArchivedProjectOrSomeoneElsesTakesNoWork() {
        leadOf(repo("mono", MONO, null, "pr"));
        when(projects.projectArchived("p1")).thenReturn(true);
        assertThatThrownBy(() -> resolve("general", CodeSpec.NONE)).hasMessageContaining("归档");
        when(projects.projectArchived("p1")).thenReturn(false);
        when(projects.member("p1", "ada")).thenReturn(false);
        assertThatThrownBy(() -> resolve("coding", CodeSpec.NONE)).hasMessageContaining("不是这个项目的成员");
    }

    @Test
    void anAgentInTheProjectThatIsNotItsLeadIsHeldToItsRepositoriesToo() {
        when(projects.projectOfAgent("other")).thenReturn(Optional.of("p1"));
        when(projects.isLead("other")).thenReturn(false);
        when(projects.member("p1", "ada")).thenReturn(true);
        when(projects.reposOfAgent("other")).thenReturn(List.of(repo("mono", MONO, "develop", "pr")));
        CodeSpec outside = new CodeSpec("/code/other", null, null);
        for (String kind : List.of("coding", "worktype")) {
            assertThatThrownBy(() -> CodeSpec.forMember(projects, "ada", "other", kind, k -> "coding".equals(k), outside))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有登记");
        }
        assertThat(CodeSpec.forMember(projects, "ada", "other", "coding", k -> "coding".equals(k), new CodeSpec("mono", null, null)))
                .isEqualTo(new CodeSpec(MONO, "develop", "pr"));
    }

    @Test
    void otherMembersAndOtherKindsOfWorkAreAsBefore() {
        when(projects.projectOfAgent("own")).thenReturn(Optional.empty());
        CodeSpec asked = new CodeSpec("/code/any", "main", "merge");
        assertThat(CodeSpec.forMember(projects, "ada", "own", "coding", k -> "coding".equals(k), asked)).isEqualTo(asked);
        assertThat(CodeSpec.forMember(null, "ada", null, "coding", k -> "coding".equals(k), asked)).isEqualTo(asked);
        assertThat(CodeSpec.forMember(projects, "ada", "own", "general", k -> "coding".equals(k), asked)).isEqualTo(CodeSpec.NONE); // no code in it
        leadOf(repo("mono", MONO, null, "pr"));
        assertThat(resolve("general", CodeSpec.NONE)).isEqualTo(CodeSpec.NONE);
    }

    @Test
    void theToolsCarryTheRepositoryAndAFailureMustNotBecomeAGeneralTask() throws Exception {
        SuperAgentService service = mock(SuperAgentService.class);
        var json = new ObjectMapper();
        var chat = new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", "s", "m", null);
        var args = json.readTree("{\"title\":\"登录限制\",\"brief\":\"做\",\"kind\":\"coding\",\"member_id\":\"lead\",\"repo\":\"mono\",\"branch\":\"dev\",\"delivery\":\"pr\"}");
        CodeSpec code = new CodeSpec("mono", "dev", "pr");
        // The kinds a plugin brings: this test's tools know "coding", so they accept it and refuse to fall back.
        var kinds = new com.superagent.task.TaskKinds(List.of(new com.superagent.plugin.api.TaskKindPlugin() {
            @Override public String kind() { return "coding"; }
            @Override public String description() { return "写或改代码"; }
            @Override public boolean codes() { return true; }
        }));
        when(service.startTask("ada", "lead", "登录限制", "做", "m", "coding", List.of(), null, code)).thenReturn("t1");
        SuperAgentTaskTools tools = new SuperAgentTaskTools(service, kinds);
        assertThat(tools.call(chat, "start_task", args).text()).contains("t1");

        when(service.startTask("ada", "lead", "登录限制", "做", "m", "coding", List.of(), null, code))
                .thenThrow(new IllegalArgumentException("没有登记"));
        assertThatThrownBy(() -> tools.call(chat, "start_task", args)).isInstanceOf(McpToolException.class)
                .hasMessageContaining("没有登记").hasMessageContaining("不要改成普通任务");

        when(service.assign("ada", "lead", "登录限制", "做", "m", "coding", List.of(), code)).thenReturn("t2");
        assertThat(new SuperAgentTools(service, null, kinds).call(chat, "assign_task", args).text()).contains("t2");

        when(service.codingTargets("ada", "lead")).thenReturn("本项目的仓库");
        assertThat(tools.call(chat, "coding_targets", json.readTree("{\"member_id\":\"lead\"}")).text()).contains("本项目的仓库");
        assertThat(SuperAgentService.CHAT_TOOLS).contains("mcp__superagent__coding_targets");
        assertThat(SuperAgentService.BACKGROUND_TOOLS).doesNotContain("mcp__superagent__coding_targets");
        assertThat(SuperAgentPrompts.chat(6)).contains("coding_targets", "项目成员都能看到");
    }

    /** Every wait of a coding task (spec, review, conflicts, delivery, even where the code is) is passed by a plain reply. */
    @Test
    void aCodingTaskIsOnlyEverAnsweredByTheUser() {
        TaskService taskService = mock(TaskService.class);
        TaskStore tasks = mock(TaskStore.class);
        SuperAgentWorkStore works = mock(SuperAgentWorkStore.class);
        SuperAgentService service = new SuperAgentService(null, null, null, taskService, tasks, null, null, null, null, null,
                null, null, works, null, null, List.of(), 0, 0, 6, "Asia/Shanghai");
        SuperAgentWork work = mock(SuperAgentWork.class);
        when(work.owner()).thenReturn("ada");
        when(works.find(any())).thenReturn(Optional.of(work));
        Task coding = mock(Task.class);
        when(coding.flow()).thenReturn("coding");
        when(coding.createdBy()).thenReturn("ada");
        when(taskService.codes("coding")).thenReturn(true);
        when(tasks.findTask("t1")).thenReturn(Optional.of(coding));

        assertThatThrownBy(() -> service.replyToTask("ada", "t1", "确认")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("task_reply");
        verify(taskService, never()).sendMessage(any(), any(), any());
    }
}
