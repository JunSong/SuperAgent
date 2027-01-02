package com.superagent.assets;

import com.superagent.api.asset.AssetDto;
import com.superagent.core.agent.AgentMember;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.ProjectFolder;
import com.superagent.core.glossary.GlossaryTerm;
import com.superagent.core.memory.MemoryScope;
import com.superagent.storage.jdbc.InCompany;
import com.superagent.storage.jdbc.PgTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.superagent.assets.AssetFixture.agent;
import static com.superagent.assets.AssetFixture.fact;
import static com.superagent.assets.AssetFixture.file;
import static com.superagent.assets.AssetFixture.project;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Who sees which rows, and which fields of them. */
@ExtendWith(InCompany.class)
class AssetLedgerReviewTest {

    private static final Instant T = Instant.parse("2027-01-01T06:00:00Z");

    private final Set<String> view = new HashSet<>();
    private final Set<String> use = new HashSet<>();
    private AssetFixture db;
    private AssetSyncService sync;
    private AssetCatalogService catalog;

    @BeforeEach
    void setUp() {
        db = new AssetFixture(PgTestDb.fresh("assets-review")).withPeople();
        sync = db.sync();
        catalog = db.catalog(sync, AssetFixture.projects(view, use));
    }

    @Test
    void aReadableFileDoesNotTellWhichHiddenProjectItIsIn() {
        db.agents.create(agent("agb", "bob", AgentStatus.ACTIVE, T));
        db.members.save(new AgentMember("agb", "carl", "bob", true, T, T));
        db.projects.save(project("p1", "并购计划", "bob", T));
        db.files.save(file("shared", "共享稿", "bob", "agb", T));
        db.folders.save(new ProjectFolder("fd1", "p1", "资料", null, false, T, T));
        db.folders.place("p1", "shared", "fd1", "user");
        view.add("p1/bob");
        sync.reconcile();
        String id = db.assets.findBySource(AssetKind.FILE, "shared").orElseThrow().id();

        for (AssetDto seen : List.of(only("carl", "FILE", null), catalog.get("carl", id))) {
            assertThat(seen.sourceId()).isEqualTo("shared");
            assertThat(seen.contentAllowed()).isTrue();
            assertThat(seen.projectId()).isNull();
            assertThat(seen.projectName()).isNull();
            assertThat(seen.extra().values()).doesNotContain("p1", "并购计划");
        }
        // Filtering by the hidden project answers exactly as for one that doesn't exist.
        var hidden = catalog.list("carl", null, null, "p1", null, null, null, 1, 50);
        assertThat(hidden).isEqualTo(catalog.list("carl", null, null, "no-such", null, null, null, 1, 50));
        assertThat(hidden.total()).isZero();

        // Both the owner and the administrator are told; permission changes count at once, without a reconcile.
        assertThat(only("bob", "FILE", "p1").projectName()).isEqualTo("并购计划");
        assertThat(only("ada", "FILE", "p1").projectName()).isEqualTo("并购计划");
        view.add("p1/carl");
        assertThat(only("carl", "FILE", "p1").projectName()).isEqualTo("并购计划");
        assertThat(catalog.get("carl", id).projectId()).isEqualTo("p1");
        view.remove("p1/carl");
        assertThat(only("carl", "FILE", null).projectId()).isNull();
        assertThat(catalog.list("carl", "FILE", null, "p1", null, null, null, 1, 50).total()).isZero();
    }

    @Test
    void departmentViewerSeesTheProjectButNothingOfItsMemoryOrGlossary() {
        db.projects.save(project("p1", "交付", "bob", T));
        db.facts.save(fact("mf2", MemoryScope.PROJECT, "p1", T));
        db.glossary.save(new GlossaryTerm("g2", "p1", "交付", List.of(), null, GlossaryTerm.MANUAL, null, "bob", T, T));
        view.addAll(Set.of("p1/carl", "p1/bob"));
        use.add("p1/bob");
        sync.reconcile();

        AssetDto seen = only("carl", "PROJECT", null);
        assertThat(seen.sourceId()).isEqualTo("p1");
        assertThat(seen.extra()).doesNotContainKey("memoryCount").containsKey("members");
        assertThat(catalog.get("carl", seen.id()).extra()).doesNotContainKey("memoryCount");
        assertThat(ids("carl", "MEMORY")).doesNotContain("PROJECT:p1");
        assertThat(ids("carl", "GLOSSARY")).doesNotContain("project:p1");
        String memoryId = db.assets.findBySource(AssetKind.MEMORY, "PROJECT:p1").orElseThrow().id();
        String glossaryId = db.assets.findBySource(AssetKind.GLOSSARY, "project:p1").orElseThrow().id();
        assertThatThrownBy(() -> catalog.get("carl", memoryId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> catalog.get("carl", glossaryId)).isInstanceOf(NotFoundException.class);

        // Whoever may read the memory sees the count, until that is taken away.
        assertThat(only("bob", "PROJECT", null).extra()).containsEntry("memoryCount", 1);
        use.clear();
        assertThat(only("bob", "PROJECT", null).extra()).doesNotContainKey("memoryCount");
        assertThat(only("ada", "PROJECT", null).extra()).containsEntry("memoryCount", 1);
        assertThat(catalog.get("ada", memoryId).contentAllowed()).isFalse();
    }

    @Test
    void aMemberWithoutViewDoesNotSeeTheProjectRow() {
        db.projects.save(project("p1", "交付", "bob", T));
        use.add("p1/bob");
        sync.reconcile();

        assertThat(ids("bob", "PROJECT")).isEmpty();
    }

    @Test
    void emptyCompanyGlossaryStaysAndSuspendedAgentIsMarked() {
        db.agents.create(agent("ag1", "bob", AgentStatus.SUSPENDED, T));
        sync.reconcile();
        AssetItem company = db.assets.findBySource(AssetKind.GLOSSARY, "company").orElseThrow();
        assertThat(company.extraJson()).contains("\"terms\":0");

        db.glossary.save(new GlossaryTerm("g1", null, "台账", List.of(), null, GlossaryTerm.MANUAL, null, "ada", T, T));
        sync.reconcile();
        db.glossary.delete("g1");
        sync.reconcile();
        assertThat(db.assets.findBySource(AssetKind.GLOSSARY, "company")).get()
                .extracting(AssetItem::id, AssetItem::status).containsExactly(company.id(), AssetStatus.ACTIVE);

        assertThat(only("bob", "AGENT", null).extra()).containsEntry("suspended", true);
        db.agents.update(agent("ag1", "bob", AgentStatus.ACTIVE, T.plusSeconds(3)));
        sync.reconcile();
        assertThat(only("bob", "AGENT", null).extra()).containsEntry("suspended", false);
    }

    @Test
    void mixedVisibilityPagesAndTotalsAgree() {
        for (int i = 0; i < 6; i++) {
            db.files.save(file("b" + i, "鲍勃" + i, "bob", null, T.plusSeconds(i)));
            db.files.save(file("c" + i, "卡尔" + i, "carl", null, T.plusSeconds(i)));
        }
        db.files.save(file("bt", "鲍勃删的", "bob", null, T).markDeleted(T.plusSeconds(9)));
        db.agents.create(agent("agb", "bob", AgentStatus.ACTIVE, T));
        db.agents.create(agent("agc", "carl", AgentStatus.ACTIVE, T));
        sync.reconcile();

        List<String> seen = new ArrayList<>();
        for (int page = 1; page <= 5; page++) {
            var rows = catalog.list("bob", null, null, null, null, null, null, page, 2);
            assertThat(rows.total()).isEqualTo(9);
            rows.items().forEach(item -> seen.add(item.sourceId()));
        }
        assertThat(seen).containsExactlyInAnyOrder("b0", "b1", "b2", "b3", "b4", "b5", "bt", "agb", "company");
        assertThat(catalog.summary("bob")).satisfies(s -> {
            assertThat(s.total()).isEqualTo(9);
            assertThat(s.byKind()).containsOnly(java.util.Map.entry("FILE", 7L), java.util.Map.entry("AGENT", 1L),
                    java.util.Map.entry("GLOSSARY", 1L));
        });
        assertThat(catalog.summary("ada").total())
                .isEqualTo(catalog.list("ada", null, null, null, null, null, null, 1, 50).total()).isEqualTo(16);
    }

    private AssetDto only(String user, String kind, String projectId) {
        List<AssetDto> items = catalog.list(user, kind, null, projectId, null, null, null, 1, 50).items();
        assertThat(items).hasSize(1);
        return items.get(0);
    }

    private List<String> ids(String user, String kind) {
        return catalog.list(user, kind, null, null, null, null, null, 1, 50).items().stream()
                .map(AssetDto::sourceId).toList();
    }
}
