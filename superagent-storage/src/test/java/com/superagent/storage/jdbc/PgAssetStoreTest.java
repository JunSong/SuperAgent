package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetScope;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetTotals;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(InCompany.class)
class PgAssetStoreTest {

    @Test
    void upsertKeepsOneRowPerSourceAndCompaniesStayApart() {
        PgAssetStore store = new PgAssetStore(PgTestDb.fresh("asset"));
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        AssetItem first = row("a1", "file-1", "方案", t);
        store.save(first);
        store.saveAll(List.of(row("a1-again", "file-1", "方案 v2", t.plusSeconds(10))));

        assertThat(store.list()).hasSize(1);
        assertThat(store.findBySource(AssetKind.FILE, "file-1")).get()
                .extracting(AssetItem::id, AssetItem::title)
                .containsExactly("a1", "方案 v2");

        TenantContext.run(InCompany.OTHER, () -> assertThat(store.list()).isEmpty());

        store.save(row("a2", "file-2", "别的稿", t));
        AssetQuery files = AssetQuery.of(AssetKind.FILE, AssetLayer.PERSONAL, null, "u1", AssetStatus.ACTIVE, "方案", true);
        assertThat(store.count(files)).isEqualTo(1);
        assertThat(store.page(files, 0, 10)).extracting(AssetItem::sourceId).containsExactly("file-1");
    }

    @Test
    void titleSearchIsLiteralAndIgnoresCase() {
        PgAssetStore store = new PgAssetStore(PgTestDb.fresh("asset-title"));
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        List<String> titles = List.of("进度100%", "编号1001", "PRD_V1草稿", "PRD-V1草稿", "增长5%", "项目计划", "上线!", "Q4 Report 终稿");
        for (int i = 0; i < titles.size(); i++) {
            store.save(row("t" + i, "s" + i, titles.get(i), t.plusSeconds(i)));
        }
        Map<String, List<String>> expected = Map.of(
                "100%", List.of("进度100%"),
                "PRD_V1", List.of("PRD_V1草稿"),
                "prd_v1草", List.of("PRD_V1草稿"),
                "%", List.of("增长5%", "进度100%"),
                "_", List.of("PRD_V1草稿"),
                "!", List.of("上线!"),
                "report 终", List.of("Q4 Report 终稿"));
        expected.forEach((q, found) -> {
            AssetQuery query = AssetQuery.of(null, null, null, null, null, q, true);
            assertThat(store.list(query)).as(q).extracting(AssetItem::title).containsExactlyElementsOf(found);
            assertThat(store.page(query, 0, 10)).as(q).isEqualTo(store.list(query));
            assertThat(store.count(query)).as(q).isEqualTo(found.size());
            assertThat(store.totals(query).total()).as(q).isEqualTo(found.size());
        });
    }

    @Test
    void totalsCountExactlyTheRowsInScope() {
        PgAssetStore store = new PgAssetStore(PgTestDb.fresh("asset-totals"));
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        store.saveAll(List.of(
                row("a1", "f1", "一", t),
                item("a2", AssetKind.FILE, "f2", AssetLayer.PROJECT, AssetStatus.DELETED, "{\"orphan\":true}", t),
                item("a3", AssetKind.FILE, "f3", AssetLayer.PERSONAL, AssetStatus.ORPHAN, null, t),
                item("a4", AssetKind.SKILL, "f1", AssetLayer.COMPANY, AssetStatus.ACTIVE, "{}", t),
                item("a5", AssetKind.SKILL, "s2", AssetLayer.COMPANY, AssetStatus.RETIRED, "{}", t)));
        AssetQuery all = AssetQuery.of(null, null, null, null, null, null, true);

        assertThat(store.totals(all)).isEqualTo(new AssetTotals(4, 2,
                Map.of(AssetKind.FILE, 3L, AssetKind.SKILL, 1L),
                Map.of(AssetLayer.PERSONAL, 2L, AssetLayer.PROJECT, 1L, AssetLayer.COMPANY, 1L)));

        // A file is named by its source, anything else by its row: skill a4 shares the source id f1 and stays out.
        AssetQuery mine = all.within(new AssetScope(Set.of("f1", "f2"), Set.of()));
        assertThat(store.list(mine)).extracting(AssetItem::id).containsExactly("a1", "a2");
        assertThat(store.totals(mine)).isEqualTo(new AssetTotals(2, 1, Map.of(AssetKind.FILE, 2L),
                Map.of(AssetLayer.PERSONAL, 1L, AssetLayer.PROJECT, 1L)));
        assertThat(store.count(all.within(new AssetScope(Set.of(), Set.of("a4"))))).isEqualTo(1);
        assertThat(store.count(all.within(new AssetScope(Set.of(), Set.of())))).isZero();
    }

    private static AssetItem row(String id, String sourceId, String title, Instant at) {
        return new AssetItem(id, AssetKind.FILE, sourceId, title, AssetLayer.PERSONAL, null, "u1", "u1",
                AssetStatus.ACTIVE, at, "{}", 0, null, at, at);
    }

    private static AssetItem item(String id, AssetKind kind, String sourceId, AssetLayer layer, AssetStatus status,
                                  String extra, Instant at) {
        return new AssetItem(id, kind, sourceId, id, layer, null, "u1", "u1", status, at, extra, 0, null, at, at);
    }
}
