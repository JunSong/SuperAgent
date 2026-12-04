package com.superagent.storage.jdbc;

import com.superagent.core.verification.VerificationCode;
import com.superagent.core.verification.VerificationStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/** Verification codes in MySQL. No {@code company_id}: a code is issued before the person is known to any company. */
public class MysqlVerificationStore implements VerificationStore {

    private final JdbcTemplate jdbc;

    public MysqlVerificationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS verification_code (
                  id           VARCHAR(64) NOT NULL,
                  phone        VARCHAR(32) NOT NULL,
                  ip           VARCHAR(64) NOT NULL,
                  code_hash    VARCHAR(128) NOT NULL,
                  expires_at   DATETIME(3) NOT NULL,
                  used         TINYINT(1)  NOT NULL DEFAULT 0,
                  failures     INT         NOT NULL DEFAULT 0,
                  locked_until DATETIME(3),
                  created_at   DATETIME(3) NOT NULL,
                  PRIMARY KEY (id),
                  KEY idx_vcode_phone (phone, created_at),
                  KEY idx_vcode_ip (ip, created_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    @Override
    public void save(VerificationCode c) {
        jdbc.update("INSERT INTO verification_code (id, phone, ip, code_hash, expires_at, used, failures, locked_until, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                c.id(), c.phone(), c.ip(), c.codeHash(), utc(c.expiresAt()), c.used(), c.failures(), utc(c.lockedUntil()), utc(c.createdAt()));
    }

    @Override
    public Optional<VerificationCode> latest(String phone) {
        return jdbc.query("SELECT * FROM verification_code WHERE phone = ? ORDER BY created_at DESC LIMIT 1", (rs, n) ->
                new VerificationCode(rs.getString("id"), rs.getString("phone"), rs.getString("ip"), rs.getString("code_hash"),
                        instant(rs.getTimestamp("expires_at")), rs.getBoolean("used"), rs.getInt("failures"),
                        instant(rs.getTimestamp("locked_until")), instant(rs.getTimestamp("created_at"))), phone)
                .stream().findFirst();
    }

    @Override
    public int countByPhoneSince(String phone, Instant since) {
        return count("phone", phone, since);
    }

    @Override
    public int countByIpSince(String ip, Instant since) {
        return count("ip", ip, since);
    }

    private int count(String column, String value, Instant since) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM verification_code WHERE " + column + " = ? AND created_at >= ?",
                Integer.class, value, utc(since));
        return n == null ? 0 : n;
    }

    @Override
    public Optional<Instant> lockedUntil(String phone, Instant now) {
        return jdbc.query("SELECT MAX(locked_until) AS l FROM verification_code WHERE phone = ? AND locked_until > ?",
                (rs, n) -> instant(rs.getTimestamp("l")), phone, utc(now)).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public int recordFailure(String id, int lockAt, Instant lockUntil) {
        jdbc.update("UPDATE verification_code SET failures = failures + 1 WHERE id = ?", id);
        Integer n = jdbc.queryForObject("SELECT failures FROM verification_code WHERE id = ?", Integer.class, id);
        if (n != null && n >= lockAt) {
            jdbc.update("UPDATE verification_code SET locked_until = ? WHERE id = ?", utc(lockUntil), id);
        }
        return n == null ? 0 : n;
    }

    @Override
    public void markUsed(String id) {
        jdbc.update("UPDATE verification_code SET used = 1 WHERE id = ?", id);
    }

    @Override
    public int deleteCreatedBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM verification_code WHERE created_at < ?", utc(cutoff));
    }

    private static LocalDateTime utc(Instant i) {
        return i == null ? null : LocalDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
