package com.superagent.assets;

import com.superagent.api.PageQuery;
import com.superagent.api.PageResult;
import com.superagent.api.asset.AssetDto;
import com.superagent.api.asset.AssetSummaryDto;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetLayer;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectStore;
import com.superagent.core.tenant.TenantContext;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
        int p = page == null || page < 1 ? 1 : page;
        int s = size == null || size < 1 ? 50 : Math.min(size, 200);
        boolean admin = access.admin(user);
        AssetQuery query = query(user, admin, kind, layer, projectId, owner, status, q);
        if (admin) {
            long total = assets.count(query);
            List<AssetItem> rows = assets.page(query, (p - 1) * s, s);
            AssetAccess.Viewer viewer = access.viewer(user, rows);
            Map<String, String> projectNames = projectNames(rows);
            List<AssetDto> items = rows.stream().map(item -> dto(viewer, item, projectNames)).toList();
            return PageResult.of(items, new PageQuery(p, s), total);
        }
        List<AssetItem> candidates = assets.list(query);
        AssetAccess.Viewer viewer = access.viewer(user);
        List<AssetItem> visible = candidates.stream().filter(item -> access.canSeeRow(viewer, item)).toList();
        int from = Math.min((p - 1) * s, visible.size());
        int to = Math.min(from + s, visible.size());
        List<AssetItem> rows = visible.subList(from, to);
        Map<String, String> projectNames = projectNames(rows);
        List<AssetDto> items = rows.stream().map(item -> dto(viewer, item, projectNames)).toList();
        return PageResult.of(items, new PageQuery(p, s), visible.size());
    }

    public AssetSummaryDto summary(String user) {
        TenantContext.require();
        sync.ensureFresh();
        boolean admin = access.admin(user);
        List<AssetItem> candidates = assets.list(AssetQuery.of(null, null, null, null, null, null, true));
        AssetAccess.Viewer viewer = access.viewer(user);
        List<AssetItem> visible = admin ? candidates
                : candidates.stream().filter(item -> access.canSeeRow(viewer, item)).toList();
        Map<String, Long> byKind = new LinkedHashMap<>();
        Map<String, Long> byLayer = new LinkedHashMap<>();
        long orphan = 0;
        for (AssetItem item : visible) {
            byKind.merge(item.kind().name(), 1L, Long::sum);
            byLayer.merge(item.layer().name(), 1L, Long::sum);
            if (orphan(item)) {
                orphan++;
            }
        }
        AssetSyncState state = sync.state();
        return new AssetSummaryDto(visible.size(), orphan, byKind, byLayer, state.lastReconcileAt(),
                AssetSyncService.publicError(state.lastError(), admin), admin);
    }

    public AssetDto get(String user, String id) {
        TenantContext.require();
        sync.ensureFresh();
        AssetItem item = assets.find(id).orElseThrow(() -> new NotFoundException("没有这件资产"));
        AssetAccess.Viewer viewer = access.viewer(user, List.of(item));
        if (!viewer.admin() && !access.canSeeRow(viewer, item) && !access.canSeeContent(viewer, item)) {
            throw new NotFoundException("没有这件资产");
        }
        if (item.status() == AssetStatus.RETIRED && !viewer.admin()) {
            throw new NotFoundException("没有这件资产");
        }
        return dto(viewer, item, projectNames(List.of(item)));
    }

    public AssetSyncState reconcile(String user) {
        if (!access.admin(user)) {
            throw new ForbiddenException("只有管理员可以对账");
        }
        AssetSyncState state = sync.reconcile();
        return new AssetSyncState(state.lastFullAt(), state.lastReconcileAt(),
                AssetSyncService.publicError(state.lastError(), true));
    }

    private AssetQuery query(String user, boolean admin, String kind, String layer, String projectId, String owner,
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
        Map<String, Object> extra = new HashMap<>(AssetAccess.extra(item));
        if (item.kind() == AssetKind.FILE && (item.status() == AssetStatus.DELETED
                || Boolean.TRUE.equals(extra.get("deleted")))) {
            extra.put("restoreAllowed", access.canRestore(viewer, item));
        }
        String projectName = item.projectId() == null ? null : projectNames.get(item.projectId());
        boolean content = access.canSeeContent(viewer, item);
        String status = displayStatus(item);
        return new AssetDto(item.id(), item.kind().name(), item.sourceId(), item.title(), item.layer().name(),
                item.projectId(), projectName, item.ownerUserId(), status, item.sourceUpdatedAt(),
                item.updatedAt(), extra, content, str(extra.get("openView")), str(extra.get("openId")));
    }

    private Map<String, String> projectNames(List<AssetItem> items) {
        Map<String, String> names = new HashMap<>();
        for (AssetItem item : items) {
            if (item.projectId() == null || names.containsKey(item.projectId())) {
                continue;
            }
            projects.find(item.projectId()).map(Project::name).ifPresent(name -> names.put(item.projectId(), name));
        }
        return names;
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
