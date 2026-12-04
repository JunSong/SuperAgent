package com.superagent.storage.jdbc;

import com.superagent.core.connector.Connector;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/** MySQL connector store: upsert via {@code REPLACE}, hard delete. */
public class MysqlConnectorStore extends AbstractJdbcConnectorStore {

    private static final List<String> SCHEMA = List.of(
            """
            CREATE TABLE IF NOT EXISTS connector (
              company_id  VARCHAR(64)   NOT NULL,
              id          VARCHAR(64)   NOT NULL,
              name        VARCHAR(255)  NOT NULL,
              description VARCHAR(1024),
              kind        VARCHAR(16)   NOT NULL,
              auth_method VARCHAR(32)   NOT NULL,
              enabled     TINYINT       NOT NULL,
              transport   VARCHAR(16)   NOT NULL,
              endpoint    VARCHAR(2048),
              token_env   VARCHAR(128),
              created_at  DATETIME(3)   NOT NULL,
              updated_at  DATETIME(3)   NOT NULL,
              category    VARCHAR(16)   NOT NULL DEFAULT 'OTHER',
              PRIMARY KEY (company_id, id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

    public MysqlConnectorStore(JdbcTemplate jdbc) {
        super(jdbc, SCHEMA);
        // Tables made before categories existed don't get the column from CREATE TABLE IF NOT EXISTS (MySQL has no
        // ADD COLUMN IF NOT EXISTS).
        Integer has = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = SCHEMA()"
                + " AND LOWER(table_name) = 'connector' AND LOWER(column_name) = 'category'", Integer.class);
        if (has == null || has == 0) {
            jdbc.execute("ALTER TABLE connector ADD COLUMN category VARCHAR(16) NOT NULL DEFAULT 'OTHER'");
        }
        Integer required = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = SCHEMA()"
                + " AND LOWER(table_name) = 'connector' AND LOWER(column_name) = 'is_required'", Integer.class);
        if (required == null || required == 0) {
            jdbc.execute("ALTER TABLE connector ADD COLUMN is_required TINYINT NOT NULL DEFAULT 0");
        }
    }

    @Override
    protected String connectorFinal() {
        return "";
    }

    @Override
    public Connector save(Connector c) {
        jdbc.update("REPLACE INTO connector " + COLUMNS + " VALUES " + VALUES, params(c));
        return c;
    }

    @Override
    public void delete(String id) {
        jdbc.update("DELETE FROM connector WHERE company_id = ? AND id = ?", TenantSchema.company(), id);
    }
}
