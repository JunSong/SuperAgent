package com.superagent.storage.jdbc;

import com.superagent.core.timing.TurnTiming;
import org.springframework.jdbc.core.JdbcTemplate;

/** MySQL turn timings: self-creating table, upsert via REPLACE. */
public class MysqlTurnTimingStore extends AbstractJdbcTurnTimingStore {

    public MysqlTurnTimingStore(JdbcTemplate jdbc) {
        super(jdbc, """
                CREATE TABLE IF NOT EXISTS turn_timing (
                  company_id  VARCHAR(64)  NOT NULL,
                  message_id  VARCHAR(64)  NOT NULL,
                  session_id  VARCHAR(64)  NOT NULL,
                  label       VARCHAR(32)  NOT NULL DEFAULT '',
                  started_at  DATETIME(3)  NOT NULL,
                  finished_at DATETIME(3)  NOT NULL,
                  prep_ms     BIGINT       NOT NULL,
                  startup_ms  BIGINT       NOT NULL,
                  model_ms    BIGINT       NOT NULL,
                  tools_ms    BIGINT       NOT NULL,
                  output_ms   BIGINT       NOT NULL,
                  retry_ms    BIGINT       NOT NULL,
                  save_ms     BIGINT       NOT NULL,
                  attempts    INT          NOT NULL,
                  tools       TEXT,
                  dispatch_ms BIGINT       NOT NULL DEFAULT 0,
                  PRIMARY KEY (company_id, message_id),
                  KEY idx_turn_timing_session (company_id, session_id, started_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        if (!TenantSchema.hasColumn(jdbc, "turn_timing", "dispatch_ms")) { // tables from before dispatch was told apart
            jdbc.execute("ALTER TABLE turn_timing ADD COLUMN dispatch_ms BIGINT NOT NULL DEFAULT 0");
        }
    }

    @Override
    protected String readFinal() {
        return "";
    }

    @Override
    public void save(TurnTiming t) {
        jdbc.update("REPLACE INTO turn_timing " + INSERT, params(t));
    }
}
