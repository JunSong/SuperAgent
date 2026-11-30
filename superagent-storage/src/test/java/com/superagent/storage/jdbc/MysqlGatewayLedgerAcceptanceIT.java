package com.superagent.storage.jdbc;

import com.superagent.core.gateway.GatewayAccountType;
import com.superagent.core.gateway.GatewayAttempt;
import com.superagent.core.gateway.GatewayAttemptStatus;
import com.superagent.core.gateway.GatewayMetering;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Optional real-MySQL ledger acceptance (A7/A9/A12). Enable with
 * {@code SUPERAGENT_MYSQL_ACCEPTANCE=1} against local {@code jdbc:mysql://127.0.0.1:3306/superagent}.
 * Each test uses a fresh company id so parallel suites cannot collide on shared ledger rows.
 */
class MysqlGatewayLedgerAcceptanceIT {

    @Test
    void abortUnsentReleasesSendingOnRealMysqlAndRespectsTenant() {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_MYSQL_ACCEPTANCE")),
                "set SUPERAGENT_MYSQL_ACCEPTANCE=1 to run");
        String company = "acc-" + UUID.randomUUID().toString().substring(0, 12);
        String other = "oth-" + UUID.randomUUID().toString().substring(0, 12);
        TenantContext.run(company, () -> {
            JdbcGatewayMetering ledger = newLedger();
            String period = "2026-11";
            String user = "acc-" + UUID.randomUUID().toString().substring(0, 8);
            ledger.putEmployee(period, user, 100);
            GatewayAttempt a = ledger.reserve(new GatewayMetering.ReserveRequest(
                    "req-" + user, "turn-" + user, "run-" + user, user, "deepseek", "deepseek-flash", period, 40));
            assertThat(ledger.beginSend(a.id())).isTrue();
            ledger.abortUnsent(a.id());
            assertThat(ledger.findEmployee(period, user)).hasValueSatisfying(acc -> {
                assertThat(acc.available()).isEqualTo(100);
                assertThat(acc.reserved()).isZero();
            });
            assertThat(ledger.listAttempts(GatewayAttemptStatus.CANCELLED, period, 20))
                    .anySatisfy(x -> assertThat(x.id()).isEqualTo(a.id()));
            TenantContext.run(other, () -> ledger.abortUnsent(a.id()));
            assertThat(ledger.findEmployee(period, user)).hasValueSatisfying(acc -> assertThat(acc.available()).isEqualTo(100));
        });
    }

    @Test
    void sameTurnFloatContinuationOnRealMysql() {
        Assumptions.assumeTrue("1".equals(System.getenv("SUPERAGENT_MYSQL_ACCEPTANCE")),
                "set SUPERAGENT_MYSQL_ACCEPTANCE=1 to run");
        String company = "flt-" + UUID.randomUUID().toString().substring(0, 12);
        TenantContext.run(company, () -> {
            JdbcGatewayMetering ledger = newLedger();
            String period = "2026-11";
            String user = "flt-" + UUID.randomUUID().toString().substring(0, 8);
            String turn = "turn-live-" + user;
            ledger.putEmployee(period, user, 100, 0, 100, 50);
            ledger.putPool(period, GatewayAccountType.FLOAT_POOL, 50);
            GatewayAttempt first = ledger.reserve(new GatewayMetering.ReserveRequest(
                    "req1-" + user, turn, "run1-" + user, user, "deepseek", "m", period, 100));
            assertThat(ledger.beginSend(first.id())).isTrue();
            assertThat(ledger.settle(first.id(), 100).status()).isEqualTo(GatewayAttemptStatus.SETTLED);
            GatewayAttempt cont = ledger.reserve(new GatewayMetering.ReserveRequest(
                    "req2-" + user, turn, "run2-" + user, user, "deepseek", "m", period, 18));
            assertThat(cont.status()).isEqualTo(GatewayAttemptStatus.RESERVED);
            assertThat(ledger.findEmployee(period, user)).hasValueSatisfying(a -> {
                assertThat(a.floatTurnId()).isEqualTo(turn);
                assertThat(a.reserved()).isEqualTo(18);
            });
            ledger.cancel(cont.id());
        });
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
