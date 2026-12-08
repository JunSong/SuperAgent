package com.superagent.worker.hub;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.Placeholders;
import com.superagent.core.process.StagedFile;
import com.superagent.core.workspace.WorkspaceRef;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A run for a Worker reaches this server at its public address, not at the Worker's own loopback. */
class PublicAddressTest {

    @Test
    void thisServersLoopbackBecomesThePublicAddressAndNothingElseChanges() {
        String mcp = "{\"mcpServers\":{\"superagent\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:18080/mcp\"}}}";
        LaunchSpec spec = LaunchSpec.in(new WorkspaceRef("w1", "/srv/ws"),
                        List.of("claude", "--mcp-config", Placeholders.run("mcp.json"), "-p", "open http://localhost:3000 and http://localhost:180801/x"))
                .env(Map.of("ANTHROPIC_BASE_URL", "http://127.0.0.1:18080/api/v1/gateway/model/anthropic",
                        "OTHER", "http://127.0.0.1:180801/x", "V6", "http://[::1]:18080/mcp"))
                .stage(StagedFile.text(Placeholders.run("mcp.json"), mcp))
                .stage(new StagedFile(Placeholders.run("blob.bin"), new byte[] {(byte) 0xff, (byte) 0xfe, 0x00}));

        LaunchSpec out = PublicAddress.forWorker(spec, 18080, "https://la.example.com");

        assertThat(out.env()).containsEntry("ANTHROPIC_BASE_URL", "https://la.example.com/api/v1/gateway/model/anthropic")
                .containsEntry("V6", "https://la.example.com/mcp")
                .containsEntry("OTHER", "http://127.0.0.1:180801/x"); // another port: not this server
        assertThat(new String(out.files().get(0).content(), StandardCharsets.UTF_8)).contains("\"url\":\"https://la.example.com/mcp\"");
        assertThat(out.files().get(1).content()).isEqualTo(new byte[] {(byte) 0xff, (byte) 0xfe, 0x00}); // not text: as it was
        assertThat(out.argv().get(4)).as("a user's own localhost, and a longer port, stay")
                .isEqualTo("open http://localhost:3000 and http://localhost:180801/x");
        assertThat(out.worker()).isEqualTo("w1");
        assertThat(out.workdir()).isEqualTo(spec.workdir());
    }

    @Test
    void theEmbeddedWorkerIsOnThisMachineAndKeepsLoopback() throws Exception {
        com.superagent.core.settings.SystemSettingStore settings = new com.superagent.core.settings.SystemSettingStore() {
            @Override public Map<String, String> all() { return Map.of(Routing.PUBLIC_URL, "https://la.example.com"); }
            @Override public void put(String key, String value) { }
        };
        try (WorkerRegistry registry = new WorkerRegistry()) {
            Routing routing = new Routing(registry, null, settings, 18080);
            Map<String, String> env = Map.of("ANTHROPIC_BASE_URL", "http://127.0.0.1:18080/api/v1/gateway/model/anthropic");
            LaunchSpec embedded = LaunchSpec.in(new WorkspaceRef(WorkerService.EMBEDDED, "/ws"), List.of("claude")).env(env);
            LaunchSpec other = LaunchSpec.in(new WorkspaceRef("w1", "/ws"), List.of("claude")).env(env);

            assertThat(routing.outbound(embedded).env()).isEqualTo(env);
            assertThat(routing.outbound(other).env().get("ANTHROPIC_BASE_URL")).startsWith("https://la.example.com/");
        }
    }
}
