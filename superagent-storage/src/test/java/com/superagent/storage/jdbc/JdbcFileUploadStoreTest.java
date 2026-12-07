package com.superagent.storage.jdbc;

import com.superagent.core.file.FileUploadStore.Upload;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** An upload in parts moves on only from where it is, and is its company's alone. */
class JdbcFileUploadStoreTest {

    @Test
    void aPartCountsOnceAndOnlyFromWhereItWas() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:upload-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        JdbcFileUploadStore store = new JdbcFileUploadStore(jdbc, JdbcFileUploadStore.MYSQL_DDL);
        Instant t = Instant.parse("2026-12-06T10:00:00Z");

        TenantContext.run("acme", () -> {
            store.create(new Upload("up1", "bob", 300, 0, 0, "local", t));
            assertThat(store.advance("up1", 0, 100)).isTrue();
            assertThat(store.advance("up1", 0, 100)).as("that part is in already").isFalse();
            assertThat(store.find("up1")).get().satisfies(u -> {
                assertThat(u.received()).isEqualTo(100);
                assertThat(u.parts()).isEqualTo(1);
            });
            assertThat(store.startedBefore(t.plusSeconds(1))).extracting(Upload::id).containsExactly("up1");
            assertThat(store.startedBefore(t)).isEmpty();
        });
        TenantContext.run("other", () -> assertThat(store.find("up1")).as("another company's").isEmpty());
        TenantContext.run("acme", () -> {
            store.delete("up1");
            assertThat(store.find("up1")).isEmpty();
        });
    }
}
