package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.RunLocationStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

/** JDBC run locations on MySQL: a row only for what doesn't run in the cloud. */
public class JdbcRunLocationStore implements RunLocationStore {

    static final String AGENT_DDL = """
            CREATE TABLE IF NOT EXISTS agent_run_location (
              company_id  VARCHAR(64)  NOT NULL,
              user_id     VARCHAR(128) NOT NULL,
              agent_id    VARCHAR(64)  NOT NULL,
              run_on      VARCHAR(16)  NOT NULL,
              PRIMARY KEY (company_id, user_id, agent_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;
    static final String TASK_DDL = """
            CREATE TABLE IF NOT EXISTS task_run_location (
              company_id  VARCHAR(64)  NOT NULL,
              task_id     VARCHAR(64)  NOT NULL,
              run_on      VARCHAR(16)  NOT NULL,
              PRIMARY KEY (company_id, task_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcRunLocationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute(AGENT_DDL);
        jdbc.execute(TASK_DDL);
    }

    @Override
    public Optional<String> ofAgent(String userId, String agentId) {
        return jdbc.query("SELECT run_on FROM agent_run_location WHERE company_id = ? AND user_id = ? AND agent_id = ?",
                (rs, n) -> rs.getString(1), TenantContext.require(), userId, agentId).stream().findFirst();
    }

    @Override
    public void setForAgent(String userId, String agentId, String runOn) {
        String company = TenantContext.require();
        jdbc.update("DELETE FROM agent_run_location WHERE company_id = ? AND user_id = ? AND agent_id = ?",
                company, userId, agentId);
        if (kept(runOn)) {
            jdbc.update("INSERT INTO agent_run_location (company_id, user_id, agent_id, run_on) VALUES (?, ?, ?, ?)",
                    company, userId, agentId, runOn);
        }
    }

    @Override
    public Optional<String> ofTask(String taskId) {
        return jdbc.query("SELECT run_on FROM task_run_location WHERE company_id = ? AND task_id = ?",
                (rs, n) -> rs.getString(1), TenantContext.require(), taskId).stream().findFirst();
    }

    @Override
    public void setForTask(String taskId, String runOn) {
        String company = TenantContext.require();
        jdbc.update("DELETE FROM task_run_location WHERE company_id = ? AND task_id = ?", company, taskId);
        if (kept(runOn)) {
            jdbc.update("INSERT INTO task_run_location (company_id, task_id, run_on) VALUES (?, ?, ?)", company, taskId, runOn);
        }
    }

    /** Every choice is kept, the cloud too: it may differ from the company's default (null: back to that). */
    private static boolean kept(String runOn) {
        return runOn != null && !runOn.isBlank();
    }
}
