package com.superagent.requirement;

import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.project.ProjectItemStore;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.UserStore;
import com.superagent.platform.settings.SettingsService;
import com.superagent.storage.jdbc.PgRequirementStore;
import com.superagent.storage.jdbc.PgRequirementTrailStore;
import com.superagent.storage.jdbc.PgTestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two-level parent and child requirements: validation, aggregation, scheduling cap and board/detail views. */
class RequirementParentTest {

    private RequirementService service;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        jdbc = PgTestDb.fresh("req-parent");
        PgRequirementStore store = new PgRequirementStore(jdbc);
        TaskStore tasks = mock(TaskStore.class);
        when(tasks.findTask(anyString())).thenReturn(Optional.empty());
        ChatStore runs = mock(ChatStore.class);
        when(runs.listMessages(anyString())).thenReturn(List.of());
        ProjectItemStore items = mock(ProjectItemStore.class);
        when(items.items(org.mockito.ArgumentMatchers.any(), anyString())).thenReturn(List.of());
        service = new RequirementService(new BuiltinRequirementSource(store), store,
                new PgRequirementTrailStore(jdbc), tasks, runs, items, mock(UserStore.class), mock(AgentStore.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Requirement create(String title, String priority, List<String> tags, String parentRef) {
        return service.create("p1", "ada", "ada",
                new RequirementDtos.Create(title, null, null, priority, tags, parentRef),
                RequirementOrigin.MANUAL, false);
    }

    @Test
    void createsOnlyTwoLevelsAndInheritsParentPriority() {
        Requirement parent = create("父需求", "high", List.of(), null);
        Requirement child = create("子需求", null, List.of(), "#" + parent.key());
        assertThat(child.parentRef()).isEqualTo(parent.key());
        assertThat(child.priority()).isEqualTo(parent.priority());

        // A child cannot itself become a parent (only two levels).
        assertThatThrownBy(() -> create("第二层", null, List.of(), child.label()))
                .hasMessageContaining("只能有两层");
        // A parent with children cannot be turned into a child.
        Requirement other = create("另一个父需求", null, List.of(), null);
        assertThatThrownBy(() -> service.update("p1", parent.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, null, null, null, null, "#" + other.key())))
                .hasMessageContaining("已有子需求");
        // A requirement cannot be its own parent.
        assertThatThrownBy(() -> service.update("p1", child.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, null, null, null, null, child.label())))
                .hasMessageContaining("自己");
        // Unknown parent is rejected.
        assertThatThrownBy(() -> create("找不到父", null, List.of(), "#999"))
                .hasMessageContaining("找不到父需求");

        // The record shows both sides.
        assertThat(service.detail("p1", parent.label(), "ada").events())
                .extracting(RequirementDtos.Event::action).contains("SPLIT");
        assertThat(service.detail("p1", child.label(), "ada").events())
                .extracting(RequirementDtos.Event::action).contains("PARENTED");
    }

    @Test
    void aggregatesStatusNeedsYouAndShowsParentProgressOnTheBoard() {
        Requirement parent = create("父需求", null, List.of("核心"), null);
        Requirement child1 = service.create("p1", "ada", "agent:a1",
                new RequirementDtos.Create("提议的子需求", null, null, null, null, parent.label()),
                RequirementOrigin.PROPOSAL, true);
        Requirement child2 = create("子需求二", null, List.of(), parent.label());
        assertThat(child1.needsYou()).isNotNull();

        // Default board shows only the parent, with aggregate status, needs-you and child progress.
        RequirementDtos.Board top = service.board("p1", "ada");
        assertThat(top.cards()).extracting(RequirementDtos.Card::key).containsExactly(parent.key());
        RequirementDtos.Card card = top.cards().get(0);
        assertThat(card.status()).isEqualTo("todo");
        assertThat(card.needsYou()).isEqualTo("approve");
        assertThat(card.childCount()).isEqualTo(2);
        assertThat(card.doneChildCount()).isZero();
        assertThat(card.needsYouChildren()).isEqualTo(1);

        // Flat board lists children too; parentRef filter lists only that parent's children.
        assertThat(service.board("p1", "ada", false, null).cards())
                .extracting(RequirementDtos.Card::key).containsExactlyInAnyOrder(parent.key(), child1.key(), child2.key());
        assertThat(service.board("p1", "ada", true, parent.label()).cards())
                .extracting(RequirementDtos.Card::key).containsExactlyInAnyOrder(child1.key(), child2.key());

        service.act("p1", child1.label(), "ada", "approve", null);
        service.act("p1", child1.label(), "ada", "to-doing", null);
        assertThat(service.board("p1", "ada").cards().get(0).status()).isEqualTo("doing");

        service.act("p1", child1.label(), "ada", "to-done", null);
        assertThat(service.board("p1", "ada").cards().get(0).status()).isEqualTo("todo");
        service.act("p1", child2.label(), "ada", "to-done", null);
        RequirementDtos.Card done = service.board("p1", "ada").cards().get(0);
        assertThat(done.status()).isEqualTo("done");
        assertThat(done.doneChildCount()).isEqualTo(2);

        // Detail: children list on the parent, parent link on the child.
        RequirementDtos.Detail parentDetail = service.detail("p1", parent.label(), "ada");
        assertThat(parentDetail.children()).extracting(RequirementDtos.Child::title)
                .containsExactlyInAnyOrder("提议的子需求", "子需求二");
        assertThat(parentDetail.card().childCount()).isEqualTo(2);
        RequirementDtos.Detail childDetail = service.detail("p1", child1.label(), "ada");
        assertThat(childDetail.parentRef()).isEqualTo(parent.key());
        assertThat(childDetail.parentLabel()).isEqualTo(parent.label());
        assertThat(childDetail.parentTitle()).isEqualTo("父需求");
        assertThat(childDetail.children()).isEmpty();
    }

    @Test
    void childCanBeReparentedOrMovedToTopLevel() {
        Requirement parent1 = create("父一", null, List.of(), null);
        Requirement parent2 = create("父二", null, List.of(), null);
        Requirement child = create("子", null, List.of(), parent1.label());

        service.update("p1", child.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, null, null, null, null, parent2.label()));
        RequirementDtos.Card moved = service.detail("p1", child.label(), "ada").card();
        assertThat(moved.parentRef()).isEqualTo(parent2.key());
        assertThat(service.detail("p1", parent1.label(), "ada").children()).isEmpty();
        assertThat(service.detail("p1", parent2.label(), "ada").children())
                .extracting(RequirementDtos.Child::key).containsExactly(child.key());
        assertThat(service.detail("p1", child.label(), "ada").events())
                .extracting(RequirementDtos.Event::action).contains("REPARENTED");

        service.update("p1", child.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, null, null, null, null, ""));
        RequirementDtos.Card top = service.detail("p1", child.label(), "ada").card();
        assertThat(top.parentRef()).isNull();
        assertThat(service.detail("p1", child.label(), "ada").events())
                .extracting(RequirementDtos.Event::action).contains("UNPARENTED");
        assertThat(service.board("p1", "ada").cards())
                .extracting(RequirementDtos.Card::key).containsExactlyInAnyOrder(parent1.key(), parent2.key(), child.key());
    }

    @Test
    void parentsHoldNoTasksAndDeletionRequiresMovingChildrenFirst() {
        Requirement parent = create("父", null, List.of(), null);
        Requirement child = create("子", null, List.of(), parent.label());

        assertThatThrownBy(() -> service.check("p1", parent.label()))
                .hasMessageContaining("父需求").hasMessageContaining("任务");
        assertThatThrownBy(() -> service.link("t1", "p1", parent.label(), "ada"))
                .hasMessageContaining("父需求");
        assertThatThrownBy(() -> service.act("p1", parent.label(), "ada", "to-doing", null))
                .hasMessageContaining("汇总");
        assertThatThrownBy(() -> service.act("p1", parent.label(), "ada", "delete", null))
                .hasMessageContaining("子需求");
        // A requirement that already has a direct task cannot become a parent.
        Requirement busy = create("有任务的", null, List.of(), null);
        service.link("t2", "p1", busy.label(), "ada");
        assertThatThrownBy(() -> create("挂不上去的子", null, List.of(), busy.label()))
                .hasMessageContaining("已有任务");

        service.update("p1", child.label(), "ada", "ada",
                new RequirementDtos.Update(null, null, null, null, null, null, ""));
        service.act("p1", parent.label(), "ada", "delete", null);
        assertThat(service.board("p1", "ada").cards()).extracting(RequirementDtos.Card::key)
                .doesNotContain(parent.key());
    }

    @Test
    void plannerOnlyPicksLeavesAndCapsConcurrentChildrenPerParent() {
        Requirement parent = create("父", null, List.of(), null);
        Requirement childA = create("子A", null, List.of(), parent.label());
        Requirement childB = create("子B", null, List.of(), parent.label());
        Requirement childC = create("子C", null, List.of(), parent.label());
        Requirement standalone = create("独立", null, List.of(), null);
        service.act("p1", childA.label(), "ada", "to-doing", null);

        List<String> ready = service.readyToPlan("p1").stream().map(Requirement::key).toList();
        assertThat(ready).doesNotContain(parent.key(), childA.key(), childC.key());
        assertThat(ready).contains(childB.key(), standalone.key());

        SettingsService settings = mock(SettingsService.class);
        when(settings.requirementChildConcurrencyLimit()).thenReturn(1);
        service.setSettings(settings);
        ready = service.readyToPlan("p1").stream().map(Requirement::key).toList();
        assertThat(ready).doesNotContain(childB.key(), childC.key());
        assertThat(ready).contains(standalone.key());

        when(settings.requirementChildConcurrencyLimit()).thenReturn(3);
        ready = service.readyToPlan("p1").stream().map(Requirement::key).toList();
        assertThat(ready).contains(childB.key(), childC.key());
    }

    @Test
    void tagFilterIncludesChildrenOfATaggedParent() {
        Requirement parent = create("带标签的父", null, List.of("核心"), null);
        create("普通的子", null, List.of(), parent.label());
        String summary = service.summary("p1", "ada", null, "核心");
        assertThat(summary).contains("普通的子");
    }

    @Test
    void parentWithOldDoneChildrenStillListsThemOnTheFlatBoard() {
        Requirement parent = create("父需求", null, List.of(), null);
        Requirement oldChild = create("早已完成的子", null, List.of(), parent.label());
        service.act("p1", oldChild.label(), "ada", "to-doing", null);
        service.act("p1", oldChild.label(), "ada", "to-done", null);
        Requirement freshChild = create("刚完成的子", null, List.of(), parent.label());
        service.act("p1", freshChild.label(), "ada", "to-doing", null);
        service.act("p1", freshChild.label(), "ada", "to-done", null);
        jdbc.update("UPDATE requirement SET updated_at = now() - interval '30 days' WHERE title = ?", "早已完成的子");

        RequirementDtos.Board flat = service.board("p1", "ada", false, null);
        assertThat(flat.cards()).extracting(RequirementDtos.Card::key).contains(oldChild.key(), freshChild.key());
        RequirementDtos.Card parentCard = flat.cards().stream()
                .filter(c -> c.key().equals(parent.key())).findFirst().orElseThrow();
        assertThat(parentCard.childCount()).isEqualTo(2);
        assertThat(parentCard.doneChildCount()).isEqualTo(2);
    }
}
