package com.superagent.worker;

import com.superagent.worker.protocol.Message;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SelfUpdateTest {

    @Test
    void theOfferedProgramIsKeptOnlyWhenItIsTheOneOffered(@TempDir Path dir) throws Exception {
        byte[] program = "release 2".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/workers/transfer/", x -> {
            boolean mine = ("Bearer lwk_test").equals(x.getRequestHeaders().getFirst("Authorization"));
            x.sendResponseHeaders(mine ? 200 : 404, mine ? program.length : -1);
            if (mine) {
                x.getResponseBody().write(program);
            }
            x.close();
        });
        server.start();
        try {
            WorkerHttp http = new WorkerHttp(URI.create("ws://127.0.0.1:" + server.getAddress().getPort() + "/ws"),
                    WorkerCredential.of("lwk_test"));
            SelfUpdate update = new SelfUpdate(dir.resolve("superagent-worker.jar"), dir, new String[0], http, () -> 0, () -> { });
            Path given = Files.write(dir.resolve("given"), program);
            String sha = SelfUpdate.sha256(given);

            Path fetched = update.fetch(new Message.Update("/api/v1/workers/transfer/t1", sha, program.length));
            assertThat(fetched).hasBinaryContent(program).hasParent(dir.resolve("update"));

            assertThatThrownBy(() -> update.fetch(new Message.Update("/api/v1/workers/transfer/t2", "f".repeat(64), program.length)))
                    .isInstanceOf(IOException.class).hasMessageContaining("doesn't match");
            try (var left = Files.list(dir.resolve("update"))) {
                assertThat(left).as("nothing of the mismatched one is kept").containsExactly(fetched);
            }
        } finally {
            server.stop(0);
        }
    }
}
