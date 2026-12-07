package com.superagent.storage.jdbc;

import com.superagent.core.worker.Worker;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The platform's Workers, found by credential; the old company Workers' table is replaced; one registration token. */
class JdbcWorkerStoreTest {

    @Test
    void aWorkerIsFoundByItsCredentialAndTheOldCompanyTableIsReplaced() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:worker-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE worker (company_id VARCHAR(64), id VARCHAR(64), token_hash CHAR(64))");
        jdbc.update("INSERT INTO worker VALUES ('acme', 'old', 'x')");
        JdbcWorkerStore store = new JdbcWorkerStore(jdbc);
        assertThat(store.list()).isEmpty();

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        store.create(new Worker("w1", Worker.Kind.SHARED, "build-01", "bwrap", 4, Worker.State.ONLINE, "1.6", "{}", now, now),
                "a".repeat(64));
        assertThat(store.byCredentialHash("a".repeat(64)).orElseThrow().id()).isEqualTo("w1");
        assertThat(store.byCredentialHash("b".repeat(64))).isEmpty();
        store.registered("w1", "build-02", "none", 8, "1.7", "{\"os\":\"linux\"}", now.plusSeconds(5));
        store.setState("w1", Worker.State.DRAINING);
        Worker w = store.find("w1").orElseThrow();
        assertThat(w).isEqualTo(new Worker("w1", Worker.Kind.SHARED, "build-02", "none", 8, Worker.State.DRAINING, "1.7",
                "{\"os\":\"linux\"}", now.plusSeconds(5), now));

        assertThat(store.registrationTokenHash()).isEmpty();
        store.setRegistrationToken("c".repeat(64), "root", now);
        store.setRegistrationToken("d".repeat(64), "root", now);
        assertThat(store.registrationTokenHash()).contains("d".repeat(64));
        assertThat(store.registrationTokenCreatedAt()).contains(now);
        new JdbcWorkerStore(jdbc); // started again: kept
        assertThat(store.list()).hasSize(1);
    }

    /** v0.4 §7: an employee's own computer is theirs, in their company; a binding code binds one, and only in time. */
    @Test
    void aPersonalWorkerIsItsOwnersAndABindingCodeIsUsedOnce() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:worker-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcWorkerStore store = new JdbcWorkerStore(jdbc);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        store.create(new Worker("p1", Worker.Kind.PERSONAL, "ada-mac", "none", 2, Worker.State.ONLINE, "1.14", "{}", now, now,
                "acme", "ada"), "e".repeat(64));
        store.create(new Worker("s1", Worker.Kind.SHARED, "build", "bwrap", 4, Worker.State.ONLINE, "1.14", "{}", now, now),
                "f".repeat(64));
        assertThat(store.find("p1").orElseThrow().ownerId()).isEqualTo("ada");
        assertThat(store.ownedBy("acme", "ada")).extracting(Worker::id).containsExactly("p1");
        assertThat(store.ownedBy("beta", "ada")).as("another company's ada").isEmpty();

        JdbcWorkerBindingStore codes = new JdbcWorkerBindingStore(jdbc);
        com.superagent.core.tenant.TenantContext.run("acme", () -> {
            codes.add("1".repeat(64), "ada", now.plusSeconds(900));
            codes.add("2".repeat(64), "bob", now.minusSeconds(1));
        });
        assertThat(codes.find("1".repeat(64), now)).get().satisfies(b -> {
            assertThat(b.userId()).isEqualTo("ada");
            assertThat(b.companyId()).isEqualTo("acme");
        });
        assertThat(codes.find("2".repeat(64), now)).as("expired").isEmpty();
        assertThat(codes.take("1".repeat(64))).isTrue();
        assertThat(codes.take("1".repeat(64))).as("used once").isFalse();
        assertThat(codes.find("1".repeat(64), now)).isEmpty();
    }

    @Test
    void runLocationsAreKeptPerCompanyAnExplicitCloudToo() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:runon-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcRunLocationStore store = new JdbcRunLocationStore(jdbc);
        com.superagent.core.tenant.TenantContext.run("acme", () -> {
            store.setForAgent("ada", "a1", "my_computer");
            store.setForTask("t1", "my_computer");
            assertThat(store.ofAgent("ada", "a1")).contains("my_computer");
            assertThat(store.ofTask("t1")).contains("my_computer");
            // The company's default may be their computer: a choice of the cloud is theirs, kept as such.
            store.setForAgent("ada", "a1", "cloud");
            assertThat(store.ofAgent("ada", "a1")).contains("cloud");
            store.setForAgent("ada", "a1", null);
            assertThat(store.ofAgent("ada", "a1")).as("no choice: the company's default").isEmpty();
        });
        com.superagent.core.tenant.TenantContext.run("beta", () -> assertThat(store.ofTask("t1")).isEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_run_location", Integer.class)).isZero();
    }
}
