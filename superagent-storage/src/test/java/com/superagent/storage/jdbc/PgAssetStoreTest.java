package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.util.List;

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

    private static AssetItem row(String id, String sourceId, String title, Instant at) {
        return new AssetItem(id, AssetKind.FILE, sourceId, title, AssetLayer.PERSONAL, null, "u1", "u1",
                AssetStatus.ACTIVE, at, "{}", 0, null, at, at);
    }
}
