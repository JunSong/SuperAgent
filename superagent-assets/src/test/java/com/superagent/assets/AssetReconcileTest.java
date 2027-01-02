package com.superagent.assets;

import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.tenant.TenantContext;
import com.superagent.storage.jdbc.InCompany;
import com.superagent.storage.jdbc.PgAssetReconcileTx;
import com.superagent.storage.jdbc.PgAssetStore;
import com.superagent.storage.jdbc.PgAssetSyncStore;
import com.superagent.storage.jdbc.PgTestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.superagent.assets.AssetFixture.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reconciling from two server instances: each has its own connection pool and its own in-process locks. */
@ExtendWith(InCompany.class)
class AssetReconcileTest {

    private static final Instant T = Instant.parse("2027-01-01T06:00:00Z");

    private final ExecutorService threads = Executors.newCachedThreadPool();
    private AssetFixture a;
    private AssetFixture b;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = PgTestDb.fresh("assets-reconcile");
        a = new AssetFixture(jdbc).withPeople();
        b = new AssetFixture(PgTestDb.another(jdbc));
        a.files.save(file("keep", "留下", "bob", null, T));
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
    }

    @Test
    void staleReadsOnTwoInstancesReconcileOnce() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        List<AssetSyncService> instances = new ArrayList<>();
        for (AssetFixture instance : List.of(a, b)) {
            instances.add(instance.sync(new PgAssetStore(instance.jdbc) {
                @Override
                public void saveAll(List<AssetItem> items) {
                    runs.incrementAndGet();
                    super.saveAll(items);
                }
            }, instance.syncStore));
        }
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AssetSyncState>> reads = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            AssetSyncService instance = instances.get(i % 2);
            reads.add(inCompany(InCompany.ID, () -> {
                start.await();
                instance.ensureFresh();
                return instance.state();
            }));
        }
        start.countDown();
        for (Future<AssetSyncState> read : reads) {
            AssetSyncState state = read.get(30, TimeUnit.SECONDS);
            assertThat(state.lastReconcileAt()).isNotNull();
            assertThat(state.lastError()).isNull();
        }
        assertThat(runs).hasValue(1);
        assertThat(a.assets.findBySource(AssetKind.FILE, "keep")).isPresent();
    }

    @Test
    void oneCompanyWaitsForItselfButNotForAnother() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = inCompany(InCompany.ID, () -> new PgAssetReconcileTx(a.jdbc).write(() -> {
            locked.countDown();
            return await(release);
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        AssetSyncService other = b.sync();
        assertThat(inCompany(InCompany.OTHER, other::reconcile).get(20, TimeUnit.SECONDS).lastError()).isNull();
        Future<AssetSyncState> same = inCompany(InCompany.ID, other::reconcile);
        awaitLockWaiter();
        assertThat(same).isNotDone();
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(same.get(20, TimeUnit.SECONDS).lastReconcileAt()).isNotNull();
    }

    @Test
    void aLateFailureDoesNotHideANewerSuccess() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AssetSyncService slow = a.sync(failing(a), new PgAssetSyncStore(a.jdbc) {
            @Override
            public boolean saveFailure(Instant basis, String error) {
                failed.countDown();
                await(release);
                return super.saveFailure(basis, error);
            }
        });
        Future<AssetSyncState> late = inCompany(InCompany.ID, slow::reconcile);
        assertThat(failed.await(20, TimeUnit.SECONDS)).isTrue();
        b.sync().reconcile();
        AssetSyncState success = b.syncStore.get().orElseThrow();
        release.countDown();

        assertThatThrownBy(() -> late.get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasRootCauseMessage("RECONCILE_FAILED");
        assertThat(b.syncStore.get()).contains(success);
        assertThat(success.lastError()).isNull();
    }

    @Test
    void aFailureAfterWaitingForAnotherInstancesSuccessIsStillRecorded() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<AssetSyncState> first = inCompany(InCompany.ID, b.sync(new PgAssetStore(b.jdbc) {
            @Override
            public void saveAll(List<AssetItem> items) {
                writing.countDown();
                await(release);
                super.saveAll(items);
            }
        }, b.syncStore)::reconcile);
        assertThat(writing.await(20, TimeUnit.SECONDS)).isTrue();
        AtomicInteger runs = new AtomicInteger();
        AssetSyncService broken = a.sync(failing(a, runs), a.syncStore);
        Future<AssetSyncState> second = inCompany(InCompany.ID, broken::reconcile);
        awaitLockWaiter();
        release.countDown();

        first.get(20, TimeUnit.SECONDS);
        assertThatThrownBy(() -> second.get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
        AssetSyncState state = a.syncStore.get().orElseThrow();
        assertThat(state.lastReconcileAt()).isNotNull();
        assertThat(state.lastError()).startsWith("RECONCILE_FAILED:");

        broken.ensureFresh(); // cooling down
        assertThat(runs).hasValue(1);
    }

    @Test
    void aFailedSecondBatchLeavesNoTraceOfTheFirst() {
        a.files.save(file("gone", "将被清除", "bob", null, T));
        a.sync().reconcile();
        List<AssetItem> before = a.assets.list();
        AssetSyncState stateBefore = a.syncStore.get().orElseThrow();
        a.files.remove("gone"); // would be retired
        for (int i = 0; i < 300; i++) {
            a.files.save(file("n" + i, "新" + i, "bob", null, T.plusSeconds(i + 1)));
        }
        // A sequence isn't rolled back, so it tells how many rows really reached the table.
        a.jdbc.execute("CREATE SEQUENCE ledger_writes");
        a.jdbc.execute("CREATE FUNCTION count_ledger_write() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN PERFORM nextval('ledger_writes'); RETURN NEW; END $$");
        a.jdbc.execute("CREATE TRIGGER count_ledger_write BEFORE INSERT ON asset_item FOR EACH ROW "
                + "EXECUTE FUNCTION count_ledger_write()");
        List<String> firstBatch = new ArrayList<>();
        AssetSyncService broken = a.sync(new PgAssetStore(a.jdbc) {
            @Override
            public void saveAll(List<AssetItem> items) {
                items.subList(0, 200).forEach(item -> firstBatch.add(item.sourceId()));
                List<AssetItem> bad = new ArrayList<>(items);
                bad.set(250, tooLong(items.get(250)));
                super.saveAll(bad);
            }
        }, a.syncStore);

        assertThatThrownBy(broken::reconcile).hasMessage("RECONCILE_FAILED");

        assertThat(a.jdbc.queryForObject("SELECT last_value FROM ledger_writes", Long.class))
                .isGreaterThanOrEqualTo(200);
        assertThat(firstBatch).filteredOn(id -> id.startsWith("n")).hasSizeGreaterThan(100)
                .allSatisfy(id -> assertThat(a.assets.findBySource(AssetKind.FILE, id)).isEmpty());
        assertThat(a.assets.list()).isEqualTo(before); // every row, every field, nothing retired
        AssetSyncState after = a.syncStore.get().orElseThrow();
        assertThat(after.lastFullAt()).isEqualTo(stateBefore.lastFullAt());
        assertThat(after.lastReconcileAt()).isEqualTo(stateBefore.lastReconcileAt());
        assertThat(after.lastError()).startsWith("RECONCILE_FAILED:").doesNotContain("too long");

        a.sync().reconcile();
        assertThat(a.syncStore.get().orElseThrow().lastError()).isNull();
        assertThat(a.assets.findBySource(AssetKind.FILE, "n299")).isPresent();
    }

    @Test
    void ledgerAndSuccessStateAreSavedTogether() {
        a.sync().reconcile();
        AssetSyncState before = a.syncStore.get().orElseThrow();
        a.files.save(file("later", "后来", "bob", null, T.plusSeconds(3)));
        AssetSyncService broken = a.sync(a.assets, new PgAssetSyncStore(a.jdbc) {
            @Override
            public void save(AssetSyncState state) {
                throw new IllegalStateException("sync save secret=carl-file");
            }
        });

        assertThatThrownBy(broken::reconcile).hasMessage("RECONCILE_FAILED");
        assertThat(a.assets.findBySource(AssetKind.FILE, "later")).isEmpty();
        assertThat(a.syncStore.get()).get().satisfies(state -> {
            assertThat(state.lastReconcileAt()).isEqualTo(before.lastReconcileAt());
            assertThat(state.lastError()).startsWith("RECONCILE_FAILED:").doesNotContain("secret");
        });
    }

    @Test
    void aFailureCoolsDownForAMinuteAndOneWithoutATimeIsRetriedAtOnce() {
        AtomicInteger runs = new AtomicInteger();
        AssetSyncService broken = a.sync(failing(a, runs), a.syncStore);

        a.syncStore.save(new AssetSyncState(null, null, failure(Instant.now().minusSeconds(30))));
        broken.ensureFresh();
        assertThat(runs).hasValue(0);
        a.syncStore.save(new AssetSyncState(null, null, failure(Instant.now().minusSeconds(61))));
        broken.ensureFresh();
        broken.ensureFresh();
        assertThat(runs).hasValue(1); // failed again, and cools down again

        a.syncStore.save(new AssetSyncState(null, null, "users down"));
        a.sync().ensureFresh();
        assertThat(a.syncStore.get()).get().satisfies(state -> {
            assertThat(state.lastError()).isNull();
            assertThat(state.lastReconcileAt()).isNotNull();
        });
    }

    private static String failure(Instant at) {
        return "RECONCILE_FAILED:trace:" + at.toEpochMilli();
    }

    private static PgAssetStore failing(AssetFixture instance) {
        return failing(instance, new AtomicInteger());
    }

    private static PgAssetStore failing(AssetFixture instance, AtomicInteger runs) {
        return new PgAssetStore(instance.jdbc) {
            @Override
            public void saveAll(List<AssetItem> items) {
                runs.incrementAndGet();
                throw new IllegalStateException("disk full");
            }
        };
    }

    private static AssetItem tooLong(AssetItem item) {
        return new AssetItem(item.id(), item.kind(), item.sourceId(), "长".repeat(501), item.layer(), item.projectId(),
                item.ownerUserId(), item.stewardUserId(), item.status(), item.sourceUpdatedAt(), item.extraJson(),
                item.useCount(), item.lastUsedAt(), item.createdAt(), item.updatedAt());
    }

    private <T> Future<T> inCompany(String company, Callable<T> work) {
        return threads.submit(() -> {
            TenantContext.set(company);
            try {
                return work.call();
            } finally {
                TenantContext.clear();
            }
        });
    }

    /** Until some instance is really waiting in PostgreSQL for a company's lock. */
    private void awaitLockWaiter() throws InterruptedException {
        JdbcTemplate watcher = PgTestDb.another(a.jdbc);
        for (int i = 0; i < 200; i++) {
            Integer waiting = watcher.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' "
                    + "AND NOT granted AND database = (SELECT oid FROM pg_database WHERE datname = current_database())",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("nobody waits for the lock");
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
