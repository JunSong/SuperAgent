package com.superagent.assets;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.asset.AssetSyncStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Fills and checks the ledger against the source modules. Idempotent. */
@Service
public class AssetSyncService {

    private static final Logger log = LoggerFactory.getLogger(AssetSyncService.class);
    static final Duration FRESH = Duration.ofMinutes(1);

    private final AssetStore assets;
    private final AssetSyncStore sync;
    private final AssetSources sources;
    private final UserStore users;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public AssetSyncService(AssetStore assets, AssetSyncStore sync, AssetSources sources, UserStore users) {
        this.assets = assets;
        this.sync = sync;
        this.sources = sources;
        this.users = users;
    }

    /** Reconciles when the last check is older than a minute, or has never run. */
    public void ensureFresh() {
        AssetSyncState state = sync.get().orElse(null);
        if (state != null && state.lastReconcileAt() != null
                && state.lastReconcileAt().isAfter(Instant.now().minus(FRESH))
                && state.lastError() == null) {
            return;
        }
        reconcile();
    }

    public AssetSyncState reconcile() {
        String company = TenantContext.require();
        Object lock = locks.computeIfAbsent(company, id -> new Object());
        synchronized (lock) {
            Instant now = Instant.now();
            try {
                apply(now);
                AssetSyncState previous = sync.get().orElse(null);
                Instant full = previous == null || previous.lastFullAt() == null ? now : previous.lastFullAt();
                AssetSyncState next = new AssetSyncState(full, now, null);
                sync.save(next);
                return next;
            } catch (RuntimeException e) {
                log.warn("asset reconcile failed for {}: {}", company, e.toString());
                AssetSyncState previous = sync.get().orElse(new AssetSyncState(null, null, null));
                AssetSyncState failed = new AssetSyncState(previous.lastFullAt(), previous.lastReconcileAt(), e.getMessage());
                sync.save(failed);
                throw e;
            }
        }
    }

    public AssetSyncState state() {
        return sync.get().orElse(new AssetSyncState(null, null, null));
    }

    private void apply(Instant now) {
        Set<String> seen = new HashSet<>();
        for (AssetDraft draft : sources.all()) {
            seen.add(key(draft.kind(), draft.sourceId()));
            upsert(draft, now);
        }
        for (AssetItem item : assets.list()) {
            if (item.status() != AssetStatus.RETIRED && !seen.contains(key(item.kind(), item.sourceId()))) {
                assets.save(retire(item, now));
            }
        }
    }

    private void upsert(AssetDraft draft, Instant now) {
        AssetItem existing = assets.findBySource(draft.kind(), draft.sourceId()).orElse(null);
        AssetStatus status = orphan(draft.ownerUserId()) && draft.status() != AssetStatus.RETIRED
                ? AssetStatus.ORPHAN : draft.status();
        String id = existing == null ? UUID.randomUUID().toString() : existing.id();
        Instant created = existing == null ? now : existing.createdAt();
        int uses = existing == null ? 0 : existing.useCount();
        Instant lastUsed = existing == null ? null : existing.lastUsedAt();
        assets.save(new AssetItem(id, draft.kind(), draft.sourceId(), draft.title(), draft.layer(), draft.projectId(),
                draft.ownerUserId(), draft.ownerUserId(), status, draft.sourceUpdatedAt(), draft.extraJson(),
                uses, lastUsed, created, now));
    }

    private boolean orphan(String ownerUserId) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            return false;
        }
        return users.findById(ownerUserId).map(u -> !u.enabled() || u.leftAt() != null).orElse(true);
    }

    private static AssetItem retire(AssetItem item, Instant now) {
        return new AssetItem(item.id(), item.kind(), item.sourceId(), item.title(), item.layer(), item.projectId(),
                item.ownerUserId(), item.stewardUserId(), AssetStatus.RETIRED, item.sourceUpdatedAt(), item.extraJson(),
                item.useCount(), item.lastUsedAt(), item.createdAt(), now);
    }

    private static String key(AssetKind kind, String sourceId) {
        return kind.name() + ":" + sourceId;
    }
}
