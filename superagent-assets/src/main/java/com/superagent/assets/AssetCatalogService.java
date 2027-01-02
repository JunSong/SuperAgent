package com.superagent.assets;

import com.superagent.api.PageQuery;
import com.superagent.api.PageResult;
import com.superagent.api.asset.AssetDto;
import com.superagent.api.asset.AssetSummaryDto;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetScope;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.asset.AssetTotals;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectStore;
import com.superagent.core.tenant.TenantContext;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Lists and opens ledger rows for the signed-in person. */
@Service
public class AssetCatalogService {

    private final AssetStore assets;
    private final AssetSyncService sync;
    private final AssetAccess access;
    private final ProjectStore projects;

    public AssetCatalogService(AssetStore assets, AssetSyncService sync, AssetAccess access, ProjectStore projects) {
        this.assets = assets;
        this.sync = sync;
        this.access = access;
        this.projects = projects;
    }

    public PageResult<AssetDto> list(String user, String kind, String layer, String projectId, String owner,
                                     String status, String q, Integer page, Integer size) {
        TenantContext.require();
        sync.ensureFresh();
        PageQuery paging = new PageQuery(page == null || page < 1 ? 1 : page,
                size == null || size < 1 ? 50 : Math.min(size, 200));
        AssetAccess.Viewer viewer = access.viewer(user);
        AssetQuery query = query(viewer.admin(), kind, layer, projectId, owner, status, q);
        if (query.projectId() != null && !viewer.mayKnowProject(query.projectId())) {
            return PageResult.of(List.of(), paging, 0); // as for a project that doesn't exist
        }
        AssetQuery shown = visibleTo(viewer, query);
        long total = assets.count(shown);
        List<AssetItem> rows = assets.page(shown, paging.offset(), paging.size());
        viewer.load(rows);
        Map<String, String> projectNames = projectNames(viewer, rows);
        return PageResult.of(rows.stream().map(item -> dto(viewer, item, projectNames)).toList(), paging, total);
    }

    public AssetSummaryDto summary(String user) {
        TenantContext.require();
        sync.ensureFresh();
        AssetAccess.Viewer viewer = access.viewer(user);
        AssetTotals totals = assets.totals(visibleTo(viewer, AssetQuery.of(null, null, null, null, null, null, true)));
        AssetSyncState state = sync.state();
        return new AssetSummaryDto(totals.total(), totals.orphan(), named(totals.byKind()), named(totals.byLayer()),
                state.lastReconcileAt(), AssetSyncService.publicError(state.lastError(), viewer.admin()),
                viewer.admin());
    }

    /**
     * The query limited to the rows this person may see, so that counting, paging and totals happen in the database.
     * Files, which grow without bound, are worked out as a set; the few rows of the other kinds are judged one by one.
     */
    private AssetQuery visibleTo(AssetAccess.Viewer viewer, AssetQuery query) {
        if (viewer.admin()) {
            return query;
        }
        Set<String> files = Set.of();
        Set<String> others = new HashSet<>();
        for (AssetKind kind : query.kind() == null ? AssetKind.values() : new AssetKind[] {query.kind()}) {
            if (kind == AssetKind.FILE) {
                files = viewer.visibleFiles();
            } else {
                List<AssetItem> rows = assets.list(query.ofKind(kind));
                viewer.lookUpProjects(rows);
                rows.stream().filter(viewer::canSeeRow).forEach(item -> others.add(item.id()));
            }
        }
        return query.within(new AssetScope(files, others));
    }

    public AssetDto get(String user, String id) {
        TenantContext.require();
        sync.ensureFresh();
        AssetItem item = assets.find(id).orElseThrow(() -> new NotFoundException("没有这件资产"));
        AssetAccess.Viewer viewer = access.viewer(user).load(List.of(item));
        boolean visible = viewer.admin()
                || (item.status() != AssetStatus.RETIRED && (viewer.canSeeRow(item) || viewer.canSeeContent(item)));
        if (!visible) {
            throw new NotFoundException("没有这件资产");
        }
        return dto(viewer, item, projectNames(viewer, List.of(item)));
    }

    public AssetSyncState reconcile(String user) {
        if (!access.admin(user)) {
            throw new ForbiddenException("只有管理员可以对账");
        }
        AssetSyncState state = sync.reconcile();
        return new AssetSyncState(state.lastFullAt(), state.lastReconcileAt(),
                AssetSyncService.publicError(state.lastError(), true));
    }

    private AssetQuery query(boolean admin, String kind, String layer, String projectId, String owner,
                             String status, String q) {
        if (owner != null && !owner.isBlank() && !admin) {
            throw new ForbiddenException("只有管理员可以按主人筛选");
        }
        AssetStatus statusFilter = parse(AssetStatus.class, status);
        boolean hideRetired = statusFilter == null;
        return AssetQuery.of(parse(AssetKind.class, kind), parse(AssetLayer.class, layer), projectId, owner,
                statusFilter, q == null ? null : q.strip(), hideRetired);
    }

    private AssetDto dto(AssetAccess.Viewer viewer, AssetItem item, Map<String, String> projectNames) {
        Map<String, Object> extra = viewer.shownExtra(item);
        String projectId = viewer.mayKnowProject(item.projectId()) ? item.projectId() : null;
        return new AssetDto(item.id(), item.kind().name(), item.sourceId(), item.title(), item.layer().name(),
                projectId, projectId == null ? null : projectNames.get(projectId), item.ownerUserId(),
                displayStatus(item), item.sourceUpdatedAt(), item.updatedAt(), extra, viewer.canSeeContent(item),
                str(extra.get("openView")), str(extra.get("openId")));
    }

    private Map<String, String> projectNames(AssetAccess.Viewer viewer, List<AssetItem> items) {
        Map<String, String> names = new HashMap<>();
        items.stream().map(AssetItem::projectId).distinct().filter(viewer::mayKnowProject)
                .forEach(id -> projects.find(id).map(Project::name).ifPresent(name -> names.put(id, name)));
        return names;
    }

    private static <E extends Enum<E>> Map<String, Long> named(Map<E, Long> counts) {
        Map<String, Long> out = new LinkedHashMap<>();
        counts.forEach((key, n) -> out.put(key.name(), n));
        return out;
    }

    private static String displayStatus(AssetItem item) {
        if (item.status() == AssetStatus.ACTIVE && orphan(item)) {
            return AssetStatus.ORPHAN.name();
        }
        return item.status().name();
    }

    static boolean orphan(AssetItem item) {
        return item.status() == AssetStatus.ORPHAN || Boolean.TRUE.equals(AssetAccess.extra(item).get("orphan"));
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("无法识别的筛选：" + raw);
        }
    }
}
