package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpSystem;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompanyMcpDatabaseTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private static CompanyMcpSystem system(String url, String config) {
        return new CompanyMcpSystem("s1", "数据库", null, null, url, CompanyMcpSystem.AUTH_NONE, null, config,
                true, "root", "root", NOW, NOW);
    }

    private static CompanyMcpOperation op(String sql, String risk) {
        return new CompanyMcpOperation("o1", "s1", "q", "q", null, "SQL", sql,
                "{\"type\":\"object\",\"properties\":{\"pattern\":{\"type\":\"string\"},\"id\":{\"type\":\"integer\"}}}",
                null, risk, true, "root", "root", NOW, NOW);
    }

    private static String seeded() throws Exception {
        String url = "jdbc:h2:mem:cmcp_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DriverManager.getConnection(url + ";DB_CLOSE_DELAY=-1", null, null);
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE tickets (id INT, name VARCHAR(50))");
            st.execute("INSERT INTO tickets VALUES (1, 'alpha'), (2, 'beta'), (3, 'alpha')");
        }
        return url;
    }

    @Test
    void queriesAreParameterizedCappedAndOnlyRead() throws Exception {
        String url = seeded();
        CompanyMcpSystem system = system(url, "{\"protocol\":\"sql\",\"allowPrivate\":true,"
                + "\"database\":{\"maxRows\":2,\"queryTimeoutSeconds\":5}}");

        // Parameters are bound as values: a quoted tautology finds nothing, ordinary values find their rows.
        var result = CompanyMcpDatabase.query(system, op("SELECT id, name FROM tickets WHERE name = :pattern ORDER BY id",
                "read"), JSON.readTree("{\"pattern\":\"' OR 1=1 --\"}"), null, null, 10_000);
        assertThat(result.text()).contains("\"rows\":[]");
        result = CompanyMcpDatabase.query(system, op("SELECT id, name FROM tickets WHERE name = :pattern ORDER BY id",
                "read"), JSON.readTree("{\"pattern\":\"alpha\"}"), null, null, 10_000);
        assertThat(result.text()).containsIgnoringCase("\"id\":1").containsIgnoringCase("\"id\":3")
                .doesNotContainIgnoringCase("\"id\":2");

        // The row cap is enforced and flagged; missing parameters are refused before any query runs.
        CompanyMcpSystem capped = system(url, "{\"protocol\":\"sql\",\"allowPrivate\":true,\"database\":{\"maxRows\":1}}");
        result = CompanyMcpDatabase.query(capped, op("SELECT id, name FROM tickets ORDER BY id", "read"),
                JSON.createObjectNode(), null, null, 10_000);
        assertThat(result.text()).contains("\"truncated\":true").doesNotContainIgnoringCase("\"id\":2");
        assertThatThrownBy(() -> CompanyMcpDatabase.query(system,
                op("SELECT id FROM tickets WHERE id = :id", "read"), JSON.createObjectNode(), null, null, 10_000))
                .isInstanceOf(CompanyMcpDatabase.Failure.class).hasMessageContaining("缺少参数：id");

        // Write / multi-statement templates are refused even before the read-only connection.
        for (String sql : new String[]{"DELETE FROM tickets", "SELECT 1; DELETE FROM tickets",
                "WITH x AS (SELECT 1) DELETE FROM tickets", "UPDATE tickets SET name = 'x'"}) {
            assertThatThrownBy(() -> CompanyMcpDatabase.checkReadOnlyTemplate(sql))
                    .isInstanceOf(CompanyMcpDatabase.Failure.class);
        }
        assertThatThrownBy(() -> CompanyMcpDatabase.query(system, op("SELECT id FROM tickets", "write"),
                JSON.createObjectNode(), null, null, 10_000))
                .isInstanceOf(CompanyMcpDatabase.Failure.class).hasMessageContaining("只读");
        try (Connection c = DriverManager.getConnection(url, null, null); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM tickets")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(3);
        }
    }

    @Test
    void jdbcAddressesAreParsedAndLocalOnesNeedAllowPrivate() {
        assertThat(CompanyMcpDatabase.hostPort("jdbc:postgresql://db.internal:5433/app"))
                .isEqualTo(new CompanyMcpDatabase.HostPort("db.internal", 5433));
        assertThat(CompanyMcpDatabase.hostPort("jdbc:mysql://db.internal/app")).isEqualTo(
                new CompanyMcpDatabase.HostPort("db.internal", 3306));
        assertThat(CompanyMcpDatabase.hostPort("jdbc:h2:mem:test")).isNull();
        assertThat(CompanyMcpDatabase.supportedUrl("jdbc:postgresql://h/d")).isTrue();
        assertThat(CompanyMcpDatabase.supportedUrl("jdbc:oracle:thin:@h:1521:x")).isFalse();
        assertThatThrownBy(() -> CompanyMcpDatabase.checkNetwork(system("jdbc:h2:mem:t", "{\"protocol\":\"sql\"}")))
                .isInstanceOf(CompanyMcpDatabase.Failure.class).hasMessageContaining("allowPrivate");
        // Options, properties and credentials in the JDBC address are refused outright.
        for (String bad : new String[]{"jdbc:h2:mem:t;INIT=RUNSCRIPT FROM 'http://x/a.sql'",
                "jdbc:postgresql://h/db?socketFactory=evil.Class", "jdbc:mysql://h/db?allowLoadLocalInfile=true",
                "{REMOVED}@h/db", "jdbc:postgresql://h/db;foo=bar", "jdbc:postgresql://h/"}) {
            assertThat(CompanyMcpDatabase.supportedUrl(bad)).as(bad).isFalse();
        }
        assertThat(CompanyMcpDatabase.supportedUrl("jdbc:postgresql://db.internal:5432/app")).isTrue();
        assertThat(CompanyMcpDatabase.supportedUrl("jdbc:h2:mem:cmcp_test")).isTrue();
        assertThat(CompanyMcpDatabase.paramNames("SELECT * FROM t WHERE a = :a AND b = :b AND c = :a"))
                .containsExactly("a", "b", "a");
    }

    @Test
    void defaultDatabaseToolsQueryListAndDescribe() throws Exception {
        String url = seeded();
        CompanyMcpSystem system = system(url, "{\"protocol\":\"sql\",\"allowPrivate\":true,"
                + "\"database\":{\"maxRows\":2}}");

        // The agent's own read-only query: capped by the configured rows, or by the limit it gives (within the cap).
        var result = CompanyMcpDatabase.queryAny(system, "SELECT id, name FROM tickets ORDER BY id", null, null, null,
                10_000);
        assertThat(result.text()).contains("\"truncated\":true").doesNotContainIgnoringCase("\"id\":3");
        result = CompanyMcpDatabase.queryAny(system, "SELECT id, name FROM tickets ORDER BY id", 3, null, null, 10_000);
        assertThat(result.text()).containsIgnoringCase("\"id\":3").doesNotContain("truncated");
        for (String sql : new String[]{"DELETE FROM tickets", "SELECT 1; DROP TABLE tickets"}) {
            assertThatThrownBy(() -> CompanyMcpDatabase.queryAny(system, sql, null, null, null, 10_000))
                    .isInstanceOf(CompanyMcpDatabase.Failure.class);
        }

        // Listing tables and describing one (the table name is a bound value, never spliced into the SQL).
        assertThat(CompanyMcpDatabase.tables(system, null, null, 10_000).text()).containsIgnoringCase("TICKETS");
        var described = CompanyMcpDatabase.describe(system, "tickets", null, null, 10_000);
        assertThat(described.text()).containsIgnoringCase("ID").containsIgnoringCase("NAME");
        assertThatThrownBy(() -> CompanyMcpDatabase.describe(system, "tickets; DROP TABLE tickets", null, null, 10_000))
                .isInstanceOf(CompanyMcpDatabase.Failure.class).hasMessageContaining("表名不合法");
    }
}
