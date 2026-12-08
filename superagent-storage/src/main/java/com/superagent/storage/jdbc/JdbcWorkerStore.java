package com.superagent.storage.jdbc;

import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The platform's Workers in MySQL. Not company-scoped (see {@link WorkerStore}): a shared Worker belongs to no company;
 * {@code company_id} and {@code owner_id} are for personal Workers, later.
 */
public class JdbcWorkerStore implements WorkerStore {

    public static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS worker (
              id            VARCHAR(64)  NOT NULL PRIMARY KEY,
              kind          VARCHAR(16)  NOT NULL,
              company_id    VARCHAR(64),
              owner_id      VARCHAR(128),
              name          VARCHAR(128) NOT NULL,
              credential    VARCHAR(255) NOT NULL,
              isolation     VARCHAR(32)  NOT NULL,
              capacity      INT          NOT NULL,
              state         VARCHAR(16)  NOT NULL,
              version       VARCHAR(64),
              info          TEXT,
              options       TEXT,
              last_seen_at  DATETIME(3),
              created_at    DATETIME(3)  NOT NULL,
              UNIQUE KEY uk_worker_credential (credential)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    public static final String MYSQL_TOKEN_DDL = """
            CREATE TABLE IF NOT EXISTS worker_registration_token (
              id          VARCHAR(16)  NOT NULL PRIMARY KEY,
              token_hash  CHAR(64)     NOT NULL,
              created_by  VARCHAR(128) NOT NULL,
              created_at  DATETIME(3)  NOT NULL
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private static final String SELECT = "SELECT id, kind, name, isolation, capacity, state, version, info, last_seen_at, "
            + "created_at, company_id, owner_id FROM worker";
    /** The one registration token: a fixed row, replaced when a new one is made. */
    private static final String SHARED = "shared";

    private final JdbcTemplate jdbc;

    public JdbcWorkerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // The company Workers before were scoped by company and had a token per Worker: dropped, not migrated (they
        // register again with the platform's registration token).
        if (TenantSchema.hasColumn(jdbc, "worker", "token_hash")) {
            jdbc.execute("DROP TABLE worker");
        }
        jdbc.execute(MYSQL_DDL);
        jdbc.execute(MYSQL_TOKEN_DDL);
    }

    @Override
    public void create(Worker w, String credentialHash) {
        jdbc.update("INSERT INTO worker (id, kind, name, credential, isolation, capacity, state, version, info, "
                        + "last_seen_at, created_at, company_id, owner_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                w.id(), w.kind().name(), w.name(), credentialHash, w.isolation(), w.capacity(), w.state().name(), w.version(),
                w.info(), w.lastSeenAt() == null ? null : Timestamp.from(w.lastSeenAt()), Timestamp.from(w.createdAt()),
                w.companyId(), w.ownerId());
    }

    @Override
    public Optional<Worker> find(String id) {
        return jdbc.query(SELECT + " WHERE id = ?", (rs, i) -> worker(rs), id).stream().findFirst();
    }

    @Override
    public List<Worker> list() {
        return jdbc.query(SELECT + " ORDER BY created_at", (rs, i) -> worker(rs));
    }

    @Override
    public List<Worker> ownedBy(String companyId, String userId) {
        return jdbc.query(SELECT + " WHERE kind = 'PERSONAL' AND company_id = ? AND owner_id = ? ORDER BY created_at",
                (rs, i) -> worker(rs), companyId, userId);
    }

    @Override
    public Optional<Worker> byCredentialHash(String hash) {
        return jdbc.query(SELECT + " WHERE credential = ?", (rs, i) -> worker(rs), hash).stream().findFirst();
    }

    @Override
    public void setState(String id, Worker.State state) {
        jdbc.update("UPDATE worker SET state = ? WHERE id = ?", state.name(), id);
    }

    @Override
    public void setCredential(String id, String credentialHash) {
        jdbc.update("UPDATE worker SET credential = ? WHERE id = ?", credentialHash, id);
    }

    @Override
    public void registered(String id, String name, String isolation, int capacity, String version, String info, Instant at) {
        jdbc.update("UPDATE worker SET name = ?, isolation = ?, capacity = ?, version = ?, info = ?, last_seen_at = ? "
                + "WHERE id = ?", name, isolation, capacity, version, info, Timestamp.from(at), id);
    }

    @Override
    public Optional<String> options(String id) {
        return jdbc.query("SELECT options FROM worker WHERE id = ?", (rs, i) -> rs.getString(1), id).stream()
                .filter(o -> o != null && !o.isBlank()).findFirst();
    }

    @Override
    public void setOptions(String id, String options) {
        jdbc.update("UPDATE worker SET options = ? WHERE id = ?", options, id);
    }

    @Override
    public void seen(String id, Instant at) {
        jdbc.update("UPDATE worker SET last_seen_at = ? WHERE id = ?", Timestamp.from(at), id);
    }

    @Override
    public Optional<String> registrationTokenHash() {
        return jdbc.queryForList("SELECT token_hash FROM worker_registration_token WHERE id = ?", String.class, SHARED)
                .stream().findFirst();
    }

    @Override
    public Optional<Instant> registrationTokenCreatedAt() {
        return jdbc.query("SELECT created_at FROM worker_registration_token WHERE id = ?",
                (rs, n) -> rs.getTimestamp(1).toInstant(), SHARED).stream().findFirst();
    }

    @Override
    public void setRegistrationToken(String hash, String createdBy, Instant at) {
        if (jdbc.update("UPDATE worker_registration_token SET token_hash = ?, created_by = ?, created_at = ? WHERE id = ?",
                hash, createdBy, Timestamp.from(at), SHARED) == 0) {
            jdbc.update("INSERT INTO worker_registration_token (id, token_hash, created_by, created_at) VALUES (?, ?, ?, ?)",
                    SHARED, hash, createdBy, Timestamp.from(at));
        }
    }

    private static Worker worker(ResultSet rs) throws SQLException {
        Timestamp seen = rs.getTimestamp(9);
        return new Worker(rs.getString(1), Worker.Kind.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4),
                rs.getInt(5), Worker.State.valueOf(rs.getString(6)), rs.getString(7), rs.getString(8),
                seen == null ? null : seen.toInstant(), rs.getTimestamp(10).toInstant(), rs.getString(11), rs.getString(12));
    }
}
