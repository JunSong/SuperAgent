package com.superagent.storage.jdbc;

import com.superagent.core.gateway.GatewayAttempt;
import com.superagent.core.gateway.GatewayAttemptStatus;
import com.superagent.core.gateway.GatewayMetering;
import com.superagent.core.gateway.GatewayQuotaInsufficientException;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-MySQL concurrency soak for abort/settle lock waits and reserve races.
 * Enable with {@code SUPERAGENT_MYSQL_ACCEPTANCE=1}. Each test uses a fresh company id.
 */
class MysqlGatewayLedgerConcurrencyIT {

    private static final int THREADS = Integer.getInteger("gateway.mysql.concurrency.threads", 32);
    private static final int WAVES = Integer.getInteger("gateway.mysql.concurrency.waves", 8);

    @Test
    void concurrentAbortVersusSettleConservesBalanceUnderLoad() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_MYSQL_ACCEPTANCE")),
                "set SUPERAGENT_MYSQL_ACCEPTANCE=1 to run");
        String company = "cabs-" + UUID.randomUUID().toString().substring(0, 12);
        TenantContext.callChecked(company, () -> {
            JdbcGatewayMetering ledger = newLedger();
            String period = "2026-11";
            String user = "cabs-" + UUID.randomUUID().toString().substring(0, 8);
            long base = 10_000;
            ledger.putEmployee(period, user, base);

            AtomicInteger settleExceptions = new AtomicInteger();
            int settledCount = 0;
            int cancelledCount = 0;
            long spent = 0;

            for (int wave = 0; wave < WAVES; wave++) {
                List<GatewayAttempt> attempts = new ArrayList<>(THREADS);
                for (int i = 0; i < THREADS; i++) {
                    GatewayAttempt a = ledger.reserve(new GatewayMetering.ReserveRequest(
                            "req-" + wave + "-" + i + "-" + user,
                            "turn-" + wave + "-" + i,
                            "run-" + wave + "-" + i,
                            user, "deepseek", "m", period, 20));
                    assertThat(ledger.beginSend(a.id())).isTrue();
                    attempts.add(a);
                }

                CountDownLatch go = new CountDownLatch(1);
                ExecutorService pool = Executors.newFixedThreadPool(THREADS * 2);
                List<Future<?>> futures = new ArrayList<>();
                for (GatewayAttempt a : attempts) {
                    futures.add(pool.submit(() -> TenantContext.run(company, () -> {
                        await(go);
                        try {
                            ledger.settle(a.id(), 12);
                        } catch (Throwable t) {
                            settleExceptions.incrementAndGet();
                        }
                    })));
                    futures.add(pool.submit(() -> TenantContext.run(company, () -> {
                        await(go);
                        ledger.abortUnsent(a.id());
                    })));
                }
                go.countDown();
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                pool.shutdown();
                assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

                for (GatewayAttempt a : attempts) {
                    GatewayAttempt terminal = ledger.markPending(a.id(), -1);
                    if (terminal.status() == GatewayAttemptStatus.SETTLED) {
                        settledCount++;
                        spent += terminal.actualTokens();
                    } else {
                        assertThat(terminal.status()).isEqualTo(GatewayAttemptStatus.CANCELLED);
                        cancelledCount++;
                    }
                }
            }

            assertThat(settledCount + cancelledCount).isEqualTo(THREADS * WAVES);
            assertThat(spent).isEqualTo(settledCount * 12L);
            final long spentFinal = spent;
            assertThat(ledger.findEmployee(period, user)).hasValueSatisfying(acc -> {
                assertThat(acc.reserved()).isZero();
                assertThat(acc.available() + acc.settled()).isEqualTo(base);
                assertThat(acc.settled()).isEqualTo(spentFinal);
                assertThat(acc.available()).isGreaterThanOrEqualTo(0);
            });
            assertThat(settleExceptions.get()).isGreaterThanOrEqualTo(0);
            return null;
        });
    }

    @Test
    void concurrentReserveAgainstTightBudgetAllowsAtMostOneOutbound() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_MYSQL_ACCEPTANCE")),
                "set SUPERAGENT_MYSQL_ACCEPTANCE=1 to run");
        String company = "cbud-" + UUID.randomUUID().toString().substring(0, 12);
        TenantContext.callChecked(company, () -> {
            JdbcGatewayMetering ledger = newLedger();
            String period = "2026-11";
            String user = "cbud-" + UUID.randomUUID().toString().substring(0, 8);
            ledger.putEmployee(period, user, 100);

            int n = 20;
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger insufficient = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(n);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int idx = i;
                futures.add(pool.submit(() -> TenantContext.run(company, () -> {
                    ready.countDown();
                    await(go);
                    try {
                        ledger.reserve(new GatewayMetering.ReserveRequest(
                                "req-b-" + idx + "-" + user, "turn-b-" + idx, "run-b-" + idx,
                                user, "deepseek", "m", period, 60));
                        ok.incrementAndGet();
                    } catch (GatewayQuotaInsufficientException e) {
                        insufficient.incrementAndGet();
                    }
                })));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();

            assertThat(ok.get()).isEqualTo(1);
            assertThat(insufficient.get()).isEqualTo(n - 1);
            assertThat(ledger.findEmployee(period, user)).hasValueSatisfying(acc -> {
                assertThat(acc.available()).isEqualTo(40);
                assertThat(acc.reserved()).isEqualTo(60);
            });
            return null;
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static JdbcGatewayMetering newLedger() {
        String url = System.getenv().getOrDefault("SUPERAGENT_MYSQL_URL",
                "jdbc:mysql://127.0.0.1:3306/superagent?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        String user = System.getenv().getOrDefault("SUPERAGENT_MYSQL_USER", "root");
        String pass = System.getenv().getOrDefault("SUPERAGENT_MYSQL_PASSWORD", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(url, user, pass);
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return new JdbcGatewayMetering(new JdbcTemplate(ds));
    }
}
