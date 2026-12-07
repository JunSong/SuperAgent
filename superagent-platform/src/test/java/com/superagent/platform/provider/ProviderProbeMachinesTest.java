package com.superagent.platform.provider;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.Placeholders;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A CLI is checked on the machine the company's runs of it use: what's found there is what those runs get. */
class ProviderProbeMachinesTest {

    @Test
    void aCheckRunsOnTheWorkerByNameAndOnlyWaitsWhenNoMachineCanTakeIt(@TempDir Path dir) throws Exception {
        ProviderProbe probe = new ProviderProbe(new CliPaths(dir.resolve("node").toString()));
        Optional<String>[] machine = new Optional[]{Optional.of("w1")};
        probe.setMachines(new com.superagent.core.worker.CliMachines() {
            @Override public Optional<String> forCli(String cli) { return machine[0]; }
            @Override public Optional<String> scratchRoot(String cli) { return Optional.empty(); }
        });

        ProviderProbe.Cli claude = probe.require("claude");
        assertThat(claude).isEqualTo(new ProviderProbe.Cli("w1", "claude"));
        LaunchSpec spec = probe.spec(claude, List.of("-p", "hi"));
        assertThat(spec.worker()).isEqualTo("w1");
        assertThat(spec.argv()).containsExactly("claude", "-p", "hi");
        assertThat(spec.findCli()).as("found there, not by a path here").isTrue();
        assertThat(spec.workdir()).isEqualTo(Path.of(Placeholders.RUN));
        assertThat(spec.env()).doesNotContainKey("PATH");

        machine[0] = Optional.empty();
        assertThatThrownBy(() -> probe.find("claude")).isInstanceOf(ProbeUnreachableException.class);
        assertThat(probe.inspect(ProviderCatalog.find("claude").orElseThrow()))
                .as("nothing known, so not 'not installed'").isEmpty();

        machine[0] = Optional.of(WorkspaceRef.LOCAL);
        String missing = "no-such-cli-" + java.util.UUID.randomUUID();
        assertThat(probe.find(missing)).as("here: looked up on this machine").isEmpty();
    }
}
