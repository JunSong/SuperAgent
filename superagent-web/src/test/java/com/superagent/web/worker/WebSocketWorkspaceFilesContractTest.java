package com.superagent.web.worker;

import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.worker.remote.RemoteWorkspaceFiles;
import com.superagent.worker.tck.WorkspaceFilesContract;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Workspaces on a Worker connected over the real endpoint meet the same contract as ones here. */
// Starts a Spring Boot application, which sets up the JVM's one Logback context as it starts: two at once break each
// other (ConcurrentModificationException in LoggerContext). Every test that starts one takes this lock.
@org.junit.jupiter.api.parallel.ResourceLock("spring-boot-logging")
class WebSocketWorkspaceFilesContractTest extends WorkspaceFilesContract {

    @TempDir
    Path tmp;

    @Override
    protected WorkspaceFiles files() {
        try {
            return new RemoteWorkspaceFiles(WorkerOverWebSocket.shared().link);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    protected WorkspaceRef newWorkspace() throws IOException {
        WorkspaceRef ws = WorkspaceRef.local(tmp.resolve("ws-" + UUID.randomUUID()).toString());
        files().ensure(ws);
        return ws;
    }

    @Override
    protected void link(WorkspaceRef ws, String path, String target) throws IOException {
        Files.createSymbolicLink(Path.of(ws.path(path)), Path.of(target));
    }

    @Override
    protected String fileOutside() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("outside-" + UUID.randomUUID()));
        return Files.writeString(dir.resolve("secret.key"), "k").toString();
    }
}
