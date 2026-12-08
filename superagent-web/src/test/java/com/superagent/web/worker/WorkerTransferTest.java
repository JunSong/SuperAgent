package com.superagent.web.worker;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.worker.hub.HttpTransfers;
import com.superagent.worker.remote.RemoteWorkspaceFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** A large file goes over a one-time HTTP slot, both ways; the slot is that Worker's alone, and works once. */
// Starts a Spring Boot application, which sets up the JVM's one Logback context as it starts: two at once break each
// other (ConcurrentModificationException in LoggerContext). Every test that starts one takes this lock.
@org.junit.jupiter.api.parallel.ResourceLock("spring-boot-logging")
class WorkerTransferTest {

    @Test
    void aLargeFileGoesThereAndBackOverHttpAndASlotIsTheWorkersAloneOnce(@TempDir Path tmp) throws Exception {
        WorkerOverWebSocket w = WorkerOverWebSocket.shared();
        HttpTransfers transfers = w.app.getBean(HttpTransfers.class);
        RemoteWorkspaceFiles files = new RemoteWorkspaceFiles(w.link, transfers);
        WorkspaceRef ws = new WorkspaceRef(w.workerId, Files.createDirectories(tmp.resolve("ws")).toString());
        byte[] big = new byte[6 * 1024 * 1024 + 7];
        new Random(42).nextBytes(big);

        TenantContext.callChecked(WorkerOverWebSocket.COMPANY, () -> {
            files.write(ws, "in/big.bin", new ByteArrayInputStream(big));
            assertThat(Files.readAllBytes(tmp.resolve("ws/in/big.bin"))).isEqualTo(big);
            assertThat(files.read(ws, "in/big.bin")).isEqualTo(big);
            assertThat(files.place(ws, "in", "big.bin", new ByteArrayInputStream(big))).isEqualTo("in/big (2).bin");
            return null;
        });

        // Not this Worker's credential, no credential, a used slot: none gets the file.
        int port = ((ServletWebServerApplicationContext) w.app).getWebServer().getPort();
        String registration = "lwk_someone-else";
        String url = TenantContext.call(WorkerOverWebSocket.COMPANY,
                () -> transfers.offer(w.workerId, new ByteArrayInputStream("secret".getBytes())));
        assertThat(get(port, url, registration)).isEqualTo(404);
        String again = TenantContext.call(WorkerOverWebSocket.COMPANY,
                () -> transfers.offer(w.workerId, new ByteArrayInputStream("secret".getBytes())));
        assertThat(get(port, again, null)).isEqualTo(404);
        String once = TenantContext.call(WorkerOverWebSocket.COMPANY,
                () -> transfers.offer(w.workerId, new ByteArrayInputStream("secret".getBytes())));
        assertThat(get(port, once, w.credential.current())).isEqualTo(200);
        assertThat(get(port, once, w.credential.current())).as("used").isEqualTo(404);
    }

    private static int get(int port, String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
