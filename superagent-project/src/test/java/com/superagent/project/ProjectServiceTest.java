package com.superagent.project;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.api.project.ProjectDto;
import com.superagent.api.project.ProjectRequests;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.memory.MemoryFact;
import com.superagent.core.project.ProjectMemberRole;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.storage.jdbc.PgTestDb;
import com.superagent.storage.jdbc.PgProjectContextStore;
import com.superagent.storage.jdbc.PgProjectFolderStore;
import com.superagent.storage.jdbc.PgProjectItemStore;
import com.superagent.storage.jdbc.PgProjectStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Who can see and use what through a project, and what archiving stops. */
class ProjectServiceTest {

    private ProjectService service;
    private PgProjectFolderStore folders;
    private PgProjectItemStore items;
    private final AgentStore agents = mock(AgentStore.class);
    private final WorkFileStore files = mock(WorkFileStore.class);

    @BeforeEach
    void setUp() {
        TenantContext.set("acme"); // the JDBC stores scope every query to a company
        JdbcTemplate jdbc = PgTestDb.fresh("projsvc");
        UserStore users = mock(UserStore.class);
        when(users.findByUsername(anyString())).thenAnswer(inv -> {
            String u = inv.getArgument(0);
            return List.of("ada", "bob", "cat").contains(u)
                    ? Optional.of(new User(u, u, u.toUpperCase(), Set.of("USER"), true, null, null, null, null, Instant.now(), Instant.now()))
                    : Optional.empty();
        });
        agent("a1", "ada", AgentKind.STANDARD);
        agent("a2", "bob", AgentKind.STANDARD);
        agent("sa", "ada", AgentKind.SUPER);
        folders = new PgProjectFolderStore(jdbc);
        items = new PgProjectItemStore(jdbc);
        service = new ProjectService(new PgProjectStore(jdbc), items, new PgProjectContextStore(jdbc), folders,
                files, agents, users, new com.superagent.storage.jdbc.PgMemoryFactStore(jdbc),
                new com.superagent.storage.jdbc.PgMemoryEventStore(jdbc));
        service.setRepoPaths(new com.superagent.storage.jdbc.JdbcProjectRepoPathStore(jdbc));
        // Every project made here gets a1 (ada's agent) as its lead.
        org.springframework.beans.factory.support.StaticListableBeanFactory beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("leads", (com.superagent.core.project.ProjectLeads) (owner, name) -> "a1");
        service.setLeads(beans.getBeanProvider(com.superagent.core.project.ProjectLeads.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void agent(String id, String owner, AgentKind kind) {
        Instant now = Instant.now();
        when(agents.find(id)).thenReturn(Optional.of(new Agent(id, id, null, null, null, null, AgentStatus.ACTIVE, owner,
                kind, now, now, null)));
    }

    @Test
    void membersShareTheProjectsAgentsAndSeeWhatTheyMade() {
        String pid = service.create("ada", "数据看板", "给 A 客户").id();
        service.addMembers(pid, "ada", List.of("bob"));
        assertThat(service.list("bob")).extracting(p -> p.name()).containsExactly("数据看板");
        assertThatThrownBy(() -> service.get(pid, "cat")).isInstanceOf(NotFoundException.class); // not a member
        assertThatThrownBy(() -> service.addMembers(pid, "bob", List.of("cat"))).isInstanceOf(ForbiddenException.class);

        assertThat(service.get(pid, "bob").leadAgentId()).isEqualTo("a1");
        assertThat(service.sharesProject("a1", "bob")).isTrue();
        assertThat(service.agentsThroughProjects("bob")).containsExactly("a1");
        assertThat(service.sharesProject("a1", "cat")).isFalse();

        service.recordTask("t1", "a1");
        service.recordFile("f1", null, "t1"); // a file follows its task's project
        assertThat(service.visibleThroughProject(ProjectItemKind.FILE, "f1", "bob")).isTrue();
        assertThat(service.filesThroughProjects("bob")).containsExactly("f1");
        assertThat(service.get(pid, "bob")).satisfies(p -> {
            assertThat(p.taskCount()).isEqualTo(1);
            assertThat(p.fileCount()).isEqualTo(1);
            assertThat(p.mine()).isFalse();
        });

        service.removeMember(pid, "ada", "bob");
        assertThat(service.sharesProject("a1", "bob")).isFalse();
        assertThat(service.visibleThroughProject(ProjectItemKind.FILE, "f1", "bob")).isFalse();
        assertThat(service.filesThroughProjects("bob")).isEmpty();
        assertThatThrownBy(() -> service.removeMember(pid, "ada", "ada")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOwnerMakesReviewersAndOnlyOwnerOrReviewerMayMerge() {
        String pid = service.create("ada", "发布流程", null).id();
        service.addMembers(pid, "ada", List.of("bob"));
        service.setMemberRole(pid, "ada", "bob", ProjectMemberRole.REVIEWER);

        assertThat(service.reviewer(pid, "bob")).isTrue();
        assertThat(service.ownerOf(pid)).isEqualTo("ada");
        assertThat(service.reviewersOf(pid)).containsExactly("bob");
        assertThat(service.canMerge(pid, "bob")).isTrue();
        assertThat(service.canMerge(pid, "ada")).isTrue();   // the owner
        assertThat(service.canMerge(pid, "cat")).isFalse();  // not a member at all
        assertThat(service.get(pid, "ada").members())
                .filteredOn(m -> m.username().equals("bob"))
                .extracting(ProjectDto.Member::role).containsExactly("reviewer");

        assertThatThrownBy(() -> service.setMemberRole(pid, "bob", "bob", ProjectMemberRole.REVIEWER))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> service.setMemberRole(pid, "ada", "cat", ProjectMemberRole.REVIEWER))
                .isInstanceOf(IllegalArgumentException.class);

        service.setMemberRole(pid, "ada", "bob", ProjectMemberRole.MEMBER);
        assertThat(service.reviewer(pid, "bob")).isFalse();
        assertThat(service.reviewersOf(pid)).isEmpty();
        assertThat(service.canMerge(pid, "bob")).isFalse();
    }

    @Test
    void onlyOneOfAProjectsAgentsIsItsLead() {
        String pid = service.create("ada", "老项目", null).id();
        agent("a3", "ada", AgentKind.STANDARD);
        items.assign(ProjectItemKind.AGENT, "a3", pid);
        assertThat(service.projectOfAgent("a1")).contains(pid);
        assertThat(service.projectOfAgent("a3")).contains(pid);

        String lead = service.leadOf(pid); // either one: both may have been put in within the same millisecond
        String other = lead.equals("a1") ? "a3" : "a1";
        assertThat(service.isLead(lead)).isTrue();
        assertThat(service.isLead(other)).isFalse();

        Agent deleted = agents.find(lead).orElseThrow().deleted();
        when(agents.find(lead)).thenReturn(Optional.of(deleted));
        assertThat(service.leadOf(pid)).isEqualTo(other);
        assertThat(service.isLead(other)).isTrue();
        assertThat(service.isLead(lead)).isFalse();

        assertThat(service.isLead("a2")).isFalse(); // in no project
        assertThat(service.isLead(null)).isFalse();
    }

    @Test
    void archivingFreezesTheProjectAndItsLead() {
        String pid = service.create("ada", "看板", null).id();
        assertThat(service.projectOfAgent("a1")).contains(pid);
        assertThat(service.projectOfAgent("a2")).isEmpty(); // anyone else's agent stays out of projects

        service.archive(pid, "ada");
        assertThat(service.archived("a1")).isTrue();
        assertThat(service.list("ada").get(0).status()).isEqualTo("archived");

        service.reopen(pid, "ada");
        assertThat(service.archived("a1")).isFalse();
    }

    @Test
    void departmentsMayReadAProjectButChangeNothing() {
        var departments = new java.util.LinkedHashMap<String, java.util.List<String>>();
        var memberships = new java.util.ArrayList<com.superagent.core.org.DepartmentMember>();
        service.setVisibility(new com.superagent.core.project.ProjectDepartmentStore() {
            @Override public java.util.List<String> list(String projectId) {
                return departments.getOrDefault(projectId, java.util.List.of());
            }
            @Override public java.util.Map<String, java.util.List<String>> all() { return departments; }
            @Override public void save(String projectId, java.util.List<String> ids) { departments.put(projectId, ids); }
            @Override public void deleteByProject(String projectId) { departments.remove(projectId); }
        });
        service.setOrg(new com.superagent.core.org.OrgStore() {
            @Override public java.util.List<com.superagent.core.org.Department> departments() {
                Instant now = Instant.now();
                return java.util.List.of(new com.superagent.core.org.Department("d1", "feishu", "d1", "R&D", null, 0,
                        null, now, now));
            }
            @Override public java.util.Optional<com.superagent.core.org.Department> department(String id) {
                return java.util.Optional.empty();
            }
            @Override public com.superagent.core.org.Department saveDepartment(com.superagent.core.org.Department d) {
                return d;
            }
            @Override public void deleteDepartment(String id) { }
            @Override public java.util.List<com.superagent.core.org.DepartmentMember> memberships() {
                return java.util.List.copyOf(memberships);
            }
            @Override public void setMemberships(String userId, java.util.List<com.superagent.core.org.DepartmentMember> rows) { }
            @Override public boolean hasMembers(String departmentId) { return false; }
        });
        String pid = service.create("ada", "数据看板", null).id();
        memberships.add(new com.superagent.core.org.DepartmentMember("cat", "d1", true, null));

        // no department yet: cat is nobody in it
        assertThatThrownBy(() -> service.get(pid, "cat")).isInstanceOf(NotFoundException.class);

        service.setDepartments(pid, "ada", java.util.List.of("d1"));
        assertThat(service.get(pid, "cat").departments()).singleElement()
                .satisfies(d -> assertThat(d.name()).isEqualTo("R&D"));
        assertThat(service.list("cat")).extracting(p -> p.id()).contains(pid);
        // reading is all a department member may do
        assertThatThrownBy(() -> service.update(pid, "cat", "x", null))
                .isInstanceOf(NotFoundException.class);
    }

    private void file(String id, String name) {
        Instant now = Instant.now();
        when(files.find(id)).thenReturn(Optional.of(new WorkFile(id, name, WorkFileKind.of(name), "text/markdown", 1, "internal", id,
                "ada", "a1", null, "chat", false, now, now, List.of("设计"), "agent")));
    }

    @Test
    void ownerConfiguresReposAndBriefMembersKeepTheMemory() {
        String pid = service.create("ada", "看板", null).id();
        service.addMembers(pid, "ada", List.of("bob"));
        service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("api", "/code/api", "main", "merge", "后端服务"));
        service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("web", "git@github.com:x/web.git", null, "pr", null));
        assertThat(service.repos(pid, "bob")).satisfiesExactly(
                r -> assertThat(r).extracting("name", "location", "defaultBranch", "delivery", "purpose")
                        .containsExactly("api", "/code/api", "main", "merge", "后端服务"),
                r -> assertThat(r).extracting("name", "delivery").containsExactly("web", "pr"));
        assertThat(service.reposOfAgent("a2")).isEmpty(); // not the project's lead
        assertThat(service.reposOfAgent("a1")).hasSize(2);

        assertThatThrownBy(() -> service.saveRepo(pid, "bob", null, new ProjectRequests.Repo("x", "/x", null, null, null)))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("x", "/x", null, "push", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("x", " ", null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.saveBrief(pid, "bob", new ProjectRequests.Brief("g", null, null, null)))
                .isInstanceOf(ForbiddenException.class);

        String mid = service.addMemory(pid, "bob", new ProjectRequests.Memory("用 UTC", "时间一律存 UTC")).id();
        service.updateMemory(pid, mid, "ada", new ProjectRequests.Memory("时间用 UTC", "库里和接口都用 UTC"));
        assertThat(service.memories(pid, "bob")).singleElement().satisfies(m -> {
            assertThat(m.title()).isEqualTo("时间用 UTC");
            assertThat(m.content()).isEqualTo("库里和接口都用 UTC");
            assertThat(m.pinned()).isTrue(); // a person's entry: distilling and agents never rewrite it
        });
        service.deleteMemory(pid, mid, "bob");
        assertThat(service.memories(pid, "ada")).isEmpty();
        assertThatThrownBy(() -> service.memories(pid, "cat")).isInstanceOf(NotFoundException.class);
    }

    @Test
    void eachMemberSaysWhereTheyKeepTheProjectsRepositoryOnTheirComputer() {
        String pid = service.create("ada", "看板", null).id();
        service.addMembers(pid, "ada", List.of("bob"));
        String repo = service.saveRepo(pid, "ada", null,
                new ProjectRequests.Repo("api", "https://github.com/x/api.git", "main", "merge", null)).get(0).id();

        assertThat(service.setMyRepoPath(pid, "bob", repo, new ProjectRequests.RepoPath(" /Users/bob/code/api ")))
                .singleElement().satisfies(r -> assertThat(r.myPath()).isEqualTo("/Users/bob/code/api"));
        assertThat(service.repos(pid, "ada")).singleElement().satisfies(r -> assertThat(r.myPath()).isNull()); // bob's own
        service.setMyRepoPath(pid, "ada", repo, new ProjectRequests.RepoPath("C:\\code\\api"));
        // The same repository however its address is written.
        assertThat(service.localRepoPath(pid, "https://GitHub.com/x/api/", "bob")).contains("/Users/bob/code/api");
        assertThat(service.localRepoPath(pid, "https://github.com/x/api", "ada")).contains("C:\\code\\api");
        assertThat(service.localRepoPath(pid, "https://github.com/x/web", "bob")).isEmpty();

        assertThatThrownBy(() -> service.setMyRepoPath(pid, "bob", repo, new ProjectRequests.RepoPath("code/api")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.setMyRepoPath(pid, "cat", repo, new ProjectRequests.RepoPath("/x")))
                .isInstanceOf(NotFoundException.class); // not a member
        service.setMyRepoPath(pid, "bob", repo, new ProjectRequests.RepoPath(""));
        assertThat(service.localRepoPath(pid, "https://github.com/x/api", "bob")).isEmpty();
    }

    @Test
    void agentsInTheProjectGetItsContextAndWriteItsMemory() {
        String pid = service.create("ada", "看板", null).id();
        service.saveBrief(pid, "ada", new ProjectRequests.Brief("十二月上线看板", "给 A 客户", "金额保留两位", "GMV：成交额"));
        service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("api", "/code/api", "main", "merge", "后端服务"));
        file("f1", "需求.md");
        service.recordFile("f1", "a1", null); // a new file of a project agent lands in the project's root
        assertThat(folders.placements(pid)).containsEntry("f1", "");

        MemoryFact m = service.writeMemoryAsAgent("a1", null, "s1", "ada", null, "接口统一返回 ApiResponse", "不要裸返回");
        assertThat(m).extracting("scopeId", "sourceRef", "createdBy").containsExactly(pid, "chat:s1", "ada");
        service.recordTask("t1", "a1");
        assertThat(service.writeMemoryAsAgent(null, "t1", null, "bob", null, "测试用 H2", null).sourceRef())
                .isEqualTo("task:t1");
        assertThatThrownBy(() -> service.writeMemoryAsAgent("a2", null, "s2", "bob", null, "x", null))
                .isInstanceOf(IllegalArgumentException.class); // a2 is in no project

        String ctx = service.context("a1", null).orElseThrow();
        assertThat(ctx).contains("十二月上线看板", "GMV：成交额", "需求.md", "仓库「api」", "后端服务", "接口统一返回 ApiResponse", "不要裸返回");
        assertThat(service.context(null, "t1")).isPresent();
        assertThat(service.context("a2", null)).isEmpty();

        String longText = "很长的说明".repeat(80);
        for (int i = 0; i < 40; i++) {
            service.writeMemoryAsAgent("a1", null, "s1", "ada", null, "约定" + i, longText);
        }
        String capped = service.context("a1", null).orElseThrow();
        assertThat(capped.length()).isLessThanOrEqualTo(ProjectContextBuilder.MAX);
        assertThat(capped).contains("十二月上线看板", "约定", "project_context_read").doesNotContain(longText);
        assertThat(service.readContext("a1", null, null)).contains(longText); // the tool reads it all
    }

    @Test
    void theOwnerSetsTheMonthlyBudgetAndOverspendBlocksNewWork() {
        String pid = service.create("ada", "看板", null).id();
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        service.setSettings(new com.superagent.core.settings.SystemSettingStore() {
            @Override public java.util.Map<String, String> all() { return new java.util.HashMap<>(saved); }
            @Override public void put(String key, String value) { if (value == null) saved.remove(key); else saved.put(key, value); }
        });
        java.util.List<com.superagent.core.usage.UsageRecord> rows = new java.util.ArrayList<>();
        service.setUsageStore(new com.superagent.core.usage.UsageStore() {
            @Override public void save(com.superagent.core.usage.UsageRecord r) { rows.add(r); }
            @Override public com.superagent.core.usage.UsageRecord latestChatTurn(String sid) { return null; }
            @Override public java.util.List<com.superagent.core.usage.UsageRecord> forTask(String taskId) { return java.util.List.of(); }
            @Override public java.util.List<com.superagent.core.usage.UsageRecord> between(String user, Instant from, Instant to) {
                return rows.stream().filter(r -> !r.at().isBefore(from) && r.at().isBefore(to)).toList();
            }
        });

        assertThat(service.budget(pid)).isNull();
        assertThat(service.budgetRefusal(pid)).isNull();
        assertThatThrownBy(() -> service.setBudget(pid, "bob", new java.math.BigDecimal("5")))
                .isInstanceOf(NotFoundException.class); // not a member
        service.setBudget(pid, "ada", new java.math.BigDecimal("5"));
        assertThat(service.budget(pid)).isEqualByComparingTo("5");
        assertThat(service.get(pid, "ada").mine()).isTrue();

        Instant now = Instant.now();
        rows.add(usage("u1", now, pid, 3.0));
        var o = service.overview(pid, "ada");
        assertThat(o.monthSpend()).isEqualByComparingTo("3");
        assertThat(o.budget()).isEqualByComparingTo("5");
        assertThat(o.days()).hasSize(1);
        assertThat(o.agents()).singleElement().satisfies(a -> assertThat(a.spend()).isEqualByComparingTo("3"));
        assertThat(service.budgetRefusal(pid)).isNull();

        rows.add(usage("u2", now, pid, 2.5));
        assertThat(service.budgetRefusal(pid)).contains("预算已用完");
        rows.add(usage("u3", now, "other-project", 100.0)); // another project's spend doesn't count
        assertThat(service.overview(pid, "ada").monthSpend()).isEqualByComparingTo("5.5");

        service.setBudget(pid, "ada", null);
        assertThat(service.budget(pid)).isNull();
        assertThat(service.budgetRefusal(pid)).isNull();
    }

    private static com.superagent.core.usage.UsageRecord usage(String id, Instant at, String projectId, double cost) {
        return new com.superagent.core.usage.UsageRecord(id, at, "ada", "chat", "a1", null, "s", "claude", "m",
                1, 0, 0, 0, 1, 0, 0, cost, null, "msg-" + id, projectId, null, 0, 0, 0, "ok", null, null);
    }

    @Test
    void archivedProjectsAreReadOnlyAndEarlierFilesMoveIntoTheirFolders() {
        String pid = service.create("ada", "看板", null).id();
        items.assign(ProjectItemKind.FILE, "old1", pid); // recorded before shared folders existed
        file("old1", "旧方案.md");
        items.assign(ProjectItemKind.FILE, "gone", pid); // deleted since: not mounted
        Instant now = Instant.now();
        when(files.find("gone")).thenReturn(Optional.of(new WorkFile("gone", "删了.md", WorkFileKind.of("删了.md"), "text/markdown",
                1, "internal", "gone", "ada", "a1", null, "chat", true, now, now, List.of(), "agent")));
        assertThat(service.mountLegacyFiles()).isEqualTo(1);
        assertThat(service.mountLegacyFiles()).isZero();
        assertThat(folders.placements(pid)).containsEntry("old1", "").doesNotContainKey("gone");
        service.forgetFile(pid, "old1");
        folders.unplace(pid, "old1");
        assertThat(service.mountLegacyFiles()).isZero(); // taken out stays out

        String mid = service.addMemory(pid, "ada", new ProjectRequests.Memory("坑", null)).id();
        service.archive(pid, "ada");
        assertThatThrownBy(() -> service.saveBrief(pid, "ada", new ProjectRequests.Brief("g", null, null, null)))
                .isInstanceOf(ProjectArchivedException.class);
        assertThatThrownBy(() -> service.saveRepo(pid, "ada", null, new ProjectRequests.Repo("x", "/x", null, null, null)))
                .isInstanceOf(ProjectArchivedException.class);
        assertThatThrownBy(() -> service.updateMemory(pid, mid, "ada", new ProjectRequests.Memory("y", null)))
                .isInstanceOf(ProjectArchivedException.class);
        assertThatThrownBy(() -> service.writeMemoryAsAgent("a1", null, "s1", "ada", null, "x", null))
                .isInstanceOf(ProjectArchivedException.class);
        assertThatThrownBy(() -> service.requireWritable(pid, "ada")).isInstanceOf(ProjectArchivedException.class);
        assertThat(service.projectArchived(pid)).isTrue();
        service.recordFile("new1", "a1", null); // an agent's output doesn't go into an archived project either
        assertThat(folders.placements(pid)).doesNotContainKey("new1");
        assertThat(service.visibleThroughProject(ProjectItemKind.FILE, "new1", "ada")).isFalse();
        assertThat(service.memories(pid, "ada")).hasSize(1); // still readable
        assertThat(service.context("a1", null)).isPresent();

        TenantContext.run("beta", () -> { // another company sees none of it
            assertThat(service.list("ada")).isEmpty();
            assertThat(service.context("a1", null)).isEmpty();
        });
    }
}
