package com.superagent.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The token is needed once: the credential given on registering is kept for its user alone and used after a restart. */
@DisabledOnOs(OS.WINDOWS)
class WorkerCredentialTest {

    @Test
    void theCredentialGivenIsKeptPrivatelyAndPreferredToTheTokenNextTime(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("data/credential");
        assertThatThrownBy(() -> WorkerCredential.load(file, " ")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SUPERAGENT_WORKER_TOKEN");

        WorkerCredential first = WorkerCredential.load(file, "lwr_token");
        assertThat(first.current()).isEqualTo("lwr_token");
        first.replace("lwk_mine");
        assertThat(first.current()).isEqualTo("lwk_mine");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");

        assertThat(WorkerCredential.load(file, "lwr_newer").current()).as("after a restart").isEqualTo("lwk_mine");
        assertThat(WorkerCredential.load(file, null).current()).isEqualTo("lwk_mine");
    }
}
