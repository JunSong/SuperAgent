package com.superagent.storage.jdbc;

import com.superagent.core.project.ProjectRepoPathStore;
import com.superagent.core.tenant.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Members' own checkouts of a project's repositories, on MySQL. */
public class JdbcProjectRepoPathStore implements ProjectRepoPathStore {

    static final String DDL = """
            CREATE TABLE IF NOT EXISTS project_repo_path (
              company_id  VARCHAR(64)   NOT NULL,
              project_id  VARCHAR(64)   NOT NULL,
              repo_id     VARCHAR(64)   NOT NULL,
              user_id     VARCHAR(128)  NOT NULL,
              path        VARCHAR(1024) NOT NULL,
              updated_at  TIMESTAMP(3)  NOT NULL,
              PRIMARY KEY (company_id, repo_id, user_id),
              KEY idx_repo_path_project (company_id, project_id, user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private final JdbcTemplate jdbc;

    public JdbcProjectRepoPathStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute(DDL);
    }

    @Override
    public Map<String, String> paths(String projectId, String user) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT repo_id, path FROM project_repo_path WHERE company_id = ? AND project_id = ? AND user_id = ?",
                rs -> {
                    out.put(rs.getString(1), rs.getString(2));
                }, TenantContext.require(), projectId, user);
        return out;
    }

    @Override
    public void set(String projectId, String repoId, String user, String path) {
        String company = TenantContext.require();
        jdbc.update("DELETE FROM project_repo_path WHERE company_id = ? AND repo_id = ? AND user_id = ?", company, repoId, user);
        if (path != null && !path.isBlank()) {
            jdbc.update("INSERT INTO project_repo_path (company_id, project_id, repo_id, user_id, path, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?)", company, projectId, repoId, user, path.strip(), Timestamp.from(Instant.now()));
        }
    }
}
