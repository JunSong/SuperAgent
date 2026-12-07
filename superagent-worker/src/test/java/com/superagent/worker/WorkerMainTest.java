package com.superagent.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerMainTest {

    @Test
    void theControlPlanesAddressComesFromTheEnvironmentUnlessGivenOnTheCommandLine() throws Exception {
        assertThat(WorkerMain.options(new String[0], "https://la.example.com").server()).isEqualTo("https://la.example.com");
        assertThat(WorkerMain.options(new String[]{"--server", "http://10.0.0.5:18080"}, "https://la.example.com").server())
                .isEqualTo("http://10.0.0.5:18080");
        assertThatThrownBy(() -> WorkerMain.options(new String[0], " ")).hasMessageContaining("SUPERAGENT_CONTROL_URL");
    }
}
