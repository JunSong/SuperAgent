package com.superagent.assets;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetReconcileTx;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Fills and checks the ledger against the source modules. Idempotent. */
@Service
public class AssetSyncService {

    private static final Logger log = LoggerFactory.getLogger(AssetSyncService.class);
    static final Duration FRESH = Duration.ofMinutes(1);
    static final Duration RETRY = Duration.ofMinutes(1);
    static final String FAILED = "RECONCILE_FAILED";

    private final AssetStore assets;
    private final AssetSyncStore sync;
    private final AssetSources sources;
    private final UserStore users;
    private final AssetReconcileTx tx;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public AssetSyncService(AssetStore assets, AssetSyncStore sync, AssetSources sources, UserStore users,
                            AssetReconcileTx tx) {
        this.assets = assets;
        this.sync = sync;
        this.sources = sources;
        this.users = users;
        this.tx = tx;
    }

    /**
     * Reconciles when the last check is older than a minute. A failed check does not fail the read:
     * the page keeps the last good ledger and retries after {@link #RETRY}.
     */
    public void ensureFresh() {
        AssetSyncState state = state();
        if (fresh(state) || coolingDown(state)) {
            return;
        }
        try {
            reconcile(false);
        } catch (RuntimeException e) {
            log.debug("asset reconcile left the last ledger in place for {}", TenantContext.require());
        }
    }

    public AssetSyncState reconcile() {
        return reconcile(true);
    }

    AssetSyncState reconcile(boolean force) {
        String company = TenantContext.require();
        Object lock = locks.computeIfAbsent(company, id -> new Object());
        synchronized (lock) {
            AtomicReference<Instant> basis = new AtomicReference<>();
            try {
                basis.set(state().lastReconcileAt());
                return tx.write(() -> {
                    // Read again under the lock: another router may have succeeded while this one waited for it.
                    AssetSyncState current = state();
                    basis.set(current.lastReconcileAt());
                    return applyIfNeeded(current, force);
                });
            } catch (RuntimeException e) {
                recordFailure(company, basis.get(), e);
                throw sanitized(e);
            }
        }
    }

    public AssetSyncState state() {
        return sync.get().orElse(new AssetSyncState(null, null, null));
    }

    private AssetSyncState applyIfNeeded(AssetSyncState current, boolean force) {
        if (!force && (fresh(current) || coolingDown(current))) {
            return current;
        }
        Instant now = Instant.now();
        Counts counts = apply(now);
        Instant full = current.lastFullAt() == null ? now : current.lastFullAt();
        AssetSyncState next = new AssetSyncState(full, now, null);
        sync.save(next);
        log.info("asset reconcile for {}: {} upserted, {} retired", TenantContext.require(), counts.upserted,
                counts.retired);
        return next;
    }

    private void recordFailure(String company, Instant basis, RuntimeException e) {
        String trace = UUID.randomUUID().toString();
        log.warn("asset reconcile failed for {} trace={}", company, trace, e);
        try {
            if (!sync.saveFailure(basis, FAILED + ":" + trace + ":" + Instant.now().toEpochMilli())) {
                log.info("asset reconcile for {} has succeeded since; failure trace={} not shown", company, trace);
            }
        } catch (RuntimeException write) {
            log.warn("asset reconcile failure state not saved for {} trace={}", company, trace, write);
        }
    }

    private static RuntimeException sanitized(RuntimeException e) {
        if (e instanceof AssetReconcileFailed) {
            return e;
        }
        return new AssetReconcileFailed();
    }

    private Counts apply(Instant now) {
        Map<String, AssetItem> existing = new HashMap<>();
        for (AssetItem item : assets.list()) {
            existing.put(key(item.kind(), item.sourceId()), item);
        }
        Map<String, User> people = new HashMap<>();
        for (User user : users.listUsers()) {
            people.put(user.id(), user);
        }
        Set<String> seen = new HashSet<>();
        List<AssetItem> writes = new ArrayList<>();
        for (AssetDraft draft : sources.all()) {
            String k = key(draft.kind(), draft.sourceId());
            seen.add(k);
            writes.add(upsert(draft, existing.get(k), people, now));
        }
        int retired = 0;
        for (AssetItem item : existing.values()) {
            if (item.status() != AssetStatus.RETIRED && !seen.contains(key(item.kind(), item.sourceId()))) {
                writes.add(retire(item, now));
                retired++;
            }
        }
        assets.saveAll(writes);
        return new Counts(seen.size(), retired);
    }

    private AssetItem upsert(AssetDraft draft, AssetItem existing, Map<String, User> people, Instant now) {
        boolean orphan = orphan(draft.ownerUserId(), people);
        AssetStatus status = draft.status();
        if (orphan && status == AssetStatus.ACTIVE) {
            status = AssetStatus.ORPHAN;
        }
        Map<String, Object> extra = new HashMap<>(AssetJson.read(draft.extraJson()));
        extra.put("orphan", orphan);
        String id = existing == null ? UUID.randomUUID().toString() : existing.id();
        Instant created = existing == null ? now : existing.createdAt();
        int uses = existing == null ? 0 : existing.useCount();
        Instant lastUsed = existing == null ? null : existing.lastUsedAt();
        return new AssetItem(id, draft.kind(), draft.sourceId(), draft.title(), draft.layer(), draft.projectId(),
                draft.ownerUserId(), draft.ownerUserId(), status, draft.sourceUpdatedAt(), AssetJson.write(extra),
                uses, lastUsed, created, now);
    }

    private static boolean orphan(String ownerUserId, Map<String, User> people) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            return false;
        }
        User user = people.get(ownerUserId);
        return user == null || !user.enabled() || user.leftAt() != null;
    }

    /** When the recorded failure happened; null when there is none or nothing tells, and then a retry is allowed. */
    private static Instant failedAt(AssetSyncState state) {
        if (state.lastError() == null) {
            return null;
        }
        String[] parts = state.lastError().split(":");
        if (parts.length >= 3 && FAILED.equals(parts[0])) {
            try {
                return Instant.ofEpochMilli(Long.parseLong(parts[2]));
            } catch (NumberFormatException ignored) {
                // an older format: fall through
            }
        }
        return state.lastReconcileAt();
    }

    static boolean fresh(AssetSyncState state) {
        return state.lastReconcileAt() != null
                && state.lastReconcileAt().isAfter(Instant.now().minus(FRESH))
                && state.lastError() == null;
    }

    static boolean coolingDown(AssetSyncState state) {
        Instant failedAt = failedAt(state);
        return failedAt != null && failedAt.isAfter(Instant.now().minus(RETRY));
    }

    static String publicError(String lastError, boolean admin) {
        if (lastError == null || lastError.isBlank()) {
            return null;
        }
        String[] parts = lastError.split(":");
        if (admin && parts.length >= 2 && FAILED.equals(parts[0])) {
            return FAILED + ":" + parts[1];
        }
        return FAILED;
    }

    private static AssetItem retire(AssetItem item, Instant now) {
        return new AssetItem(item.id(), item.kind(), item.sourceId(), item.title(), item.layer(), item.projectId(),
                item.ownerUserId(), item.stewardUserId(), AssetStatus.RETIRED, item.sourceUpdatedAt(), item.extraJson(),
                item.useCount(), item.lastUsedAt(), item.createdAt(), now);
    }

    private static String key(AssetKind kind, String sourceId) {
        return kind.name() + ":" + sourceId;
    }

    private record Counts(int upserted, int retired) {
    }

    static final class AssetReconcileFailed extends RuntimeException {
        AssetReconcileFailed() {
            super(FAILED);
        }
    }
}
