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
import org.springframework.transaction.annotation.Transactional;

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

/** Fills and checks the ledger against the source modules. Idempotent. */
@Service
public class AssetSyncService {

    private static final Logger log = LoggerFactory.getLogger(AssetSyncService.class);
    static final Duration FRESH = Duration.ofMinutes(1);
    static final Duration RETRY = Duration.ofMinutes(1);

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

    /**
     * Reconciles when the last check is older than a minute. A failed check does not fail the read:
     * the page keeps the last good ledger and retries after {@link #RETRY}.
     */
    public void ensureFresh() {
        AssetSyncState state = sync.get().orElse(null);
        if (fresh(state) || coolingDown(state)) {
            return;
        }
        try {
            reconcile();
        } catch (RuntimeException e) {
            log.warn("asset reconcile failed for {}: {}", TenantContext.require(), e.toString());
        }
    }

    @Transactional
    public AssetSyncState reconcile() {
        String company = TenantContext.require();
        Object lock = locks.computeIfAbsent(company, id -> new Object());
        synchronized (lock) {
            Instant now = Instant.now();
            try {
                Counts counts = apply(now);
                AssetSyncState previous = sync.get().orElse(null);
                Instant full = previous == null || previous.lastFullAt() == null ? now : previous.lastFullAt();
                AssetSyncState next = new AssetSyncState(full, now, null);
                sync.save(next);
                log.info("asset reconcile for {}: {} upserted, {} retired", company, counts.upserted, counts.retired);
                return next;
            } catch (RuntimeException e) {
                log.warn("asset reconcile failed for {}: {}", company, e.toString());
                AssetSyncState previous = sync.get().orElse(new AssetSyncState(null, null, null));
                sync.save(new AssetSyncState(previous.lastFullAt(), now, e.getMessage()));
                throw e;
            }
        }
    }

    public AssetSyncState state() {
        return sync.get().orElse(new AssetSyncState(null, null, null));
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

    private static boolean fresh(AssetSyncState state) {
        return state != null && state.lastReconcileAt() != null
                && state.lastReconcileAt().isAfter(Instant.now().minus(FRESH))
                && state.lastError() == null;
    }

    private static boolean coolingDown(AssetSyncState state) {
        return state != null && state.lastError() != null && state.lastReconcileAt() != null
                && state.lastReconcileAt().isAfter(Instant.now().minus(RETRY));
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
}
