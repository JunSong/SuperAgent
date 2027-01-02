package com.superagent.storage.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A real PostgreSQL database for a test: the schema comes from the same Flyway scripts as production, migrated once
 * into a template; each {@link #fresh} is a copy of it under a random name, so tests running in parallel share nothing.
 * Every database made is dropped when the JVM exits.
 *
 * <p>Where: {@code SUPERAGENT_PG_TEST_URL} (default {@code jdbc:postgresql://127.0.0.1:5432/postgres}) with
 * {@code SUPERAGENT_PG_TEST_USER} / {@code SUPERAGENT_PG_TEST_PASSWORD} (default {@code superagent}, no password).
 * The role needs CREATEDB; extensions a superuser must create ({@code vector}) are expected in {@code template1}.
 */
public final class PgTestDb {

    private static final String ADMIN_URL = env("SUPERAGENT_PG_TEST_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
    private static final String USER = env("SUPERAGENT_PG_TEST_USER", "superagent");
    private static final String PASSWORD = env("SUPERAGENT_PG_TEST_PASSWORD", "");
    private static final List<String> MADE = new CopyOnWriteArrayList<>();
    /** Pools this JVM opened, oldest first: a pool is made per fresh database (often per test method). */
    private static final List<HikariDataSource> POOLS = new CopyOnWriteArrayList<>();
    /** How many pools may hold a connection before the oldest idle one is closed (the server allows 100 connections). */
    private static final int MAX_OPEN_POOLS = 40;
    private static volatile String template;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(PgTestDb::dropAll, "pg-test-cleanup"));
    }

    private PgTestDb() {
    }

    /** A new database with the current schema; {@code label} only makes its name readable in a listing. */
    public static JdbcTemplate fresh(String label) {
        String name = name(label);
        String tpl = template();
        for (int attempt = 0; ; attempt++) {
            try {
                admin("CREATE DATABASE " + name + " TEMPLATE " + tpl);
                break;
            } catch (SQLException e) {
                // Two copies of one template started at the same instant: the second waits and tries again.
                if (attempt >= 20 || !"55006".equals(e.getSQLState())) {
                    throw new IllegalStateException("could not create test database " + name, e);
                }
                sleepQuietly(50L * (attempt + 1));
            }
        }
        MADE.add(name);
        return connect(name);
    }

    /** The same database through a pool of its own, as a second server instance has it. */
    public static JdbcTemplate another(JdbcTemplate db) {
        HikariDataSource pool = (HikariDataSource) ((TenantDataSource) db.getDataSource()).delegate();
        String url = pool.getJdbcUrl();
        int q = url.indexOf('?');
        String path = q < 0 ? url : url.substring(0, q);
        return connect(path.substring(path.lastIndexOf('/') + 1));
    }

    private static JdbcTemplate connect(String name) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(urlOf(name));
        cfg.setUsername(USER);
        cfg.setPassword(PASSWORD);
        cfg.setConnectionInitSql(PgSchema.SESSION_INIT); // exactly as production
        // One connection per test database, and given back quickly: a pool is made per fresh database (often per test
        // method), the classes run side by side, and the server's connection budget (100 by default) is shared.
        cfg.setMaximumPoolSize(1);
        cfg.setMinimumIdle(0);
        cfg.setIdleTimeout(5_000);
        cfg.setMaxLifetime(30_000);
        cfg.setPoolName("pg-test-" + name);
        HikariDataSource pool = new HikariDataSource(cfg);
        POOLS.add(pool);
        evictIdlePools();
        // Exactly as production, row-level security included: every borrow sets app.company_id.
        return new JdbcTemplate(new TenantDataSource(pool));
    }

    /** Keeps the JVM under the server's connection budget: a pool with nothing in flight is closed and forgotten. */
    private static void evictIdlePools() {
        while (POOLS.size() > MAX_OPEN_POOLS) {
            boolean closed = false;
            for (HikariDataSource pool : POOLS) {
                var bean = pool.getHikariPoolMXBean();
                if (bean == null || bean.getActiveConnections() > 0) {
                    continue;
                }
                pool.close();
                POOLS.remove(pool);
                closed = true;
                break;
            }
            if (!closed) {
                return; // everything is busy; the next fresh() tries again
            }
        }
    }


    private static String template() {
        String t = template;
        if (t != null) {
            return t;
        }
        synchronized (PgTestDb.class) {
            if (template == null) {
                String name = name("template");
                try {
                    admin("CREATE DATABASE " + name);
                } catch (SQLException e) {
                    throw new IllegalStateException("could not create the test template database", e);
                }
                MADE.add(name);
                PgSchema.migrateShared(new DriverManagerDataSource(urlOf(name), USER, PASSWORD)); // one connection per call: nothing stays open, so the template can be copied
                template = name;
            }
            return template;
        }
    }

    private static String name(String label) {
        String clean = label == null ? "t" : label.toLowerCase().replaceAll("[^a-z0-9]", "");
        if (clean.length() > 20) {
            clean = clean.substring(0, 20);
        }
        return "sa_t_" + clean + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String urlOf(String database) {
        int q = ADMIN_URL.indexOf('?');
        String base = q < 0 ? ADMIN_URL : ADMIN_URL.substring(0, q);
        String params = q < 0 ? "" : ADMIN_URL.substring(q);
        return base.substring(0, base.lastIndexOf('/') + 1) + database + params;
    }

    private static void admin(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(ADMIN_URL, USER, PASSWORD); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void dropAll() {
        for (HikariDataSource pool : POOLS) {
            try {
                pool.close();
            } catch (RuntimeException ignored) {
                // best effort at exit
            }
        }
        // Copies first, the template last (it can't be dropped while copies are being made from it).
        for (int i = MADE.size() - 1; i >= 0; i--) {
            try {
                admin("DROP DATABASE IF EXISTS " + MADE.get(i) + " WITH (FORCE)");
            } catch (SQLException ignored) {
                // best effort at exit; a leftover sa_t_* database is harmless and can be dropped by hand
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}
