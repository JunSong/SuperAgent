package com.superagent.worker.tck;

import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.worker.remote.RemoteWorkspaceFiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Workspaces on a Worker, reached through the protocol, meet the same contract as ones here. */
class RemoteWorkspaceFilesContractTest extends WorkspaceFilesContract {

    @TempDir
    Path tmp;

    private final OverTheProtocol wire = new OverTheProtocol();
    private final RemoteWorkspaceFiles files = new RemoteWorkspaceFiles(wire.link);

    @AfterEach
    void disconnect() {
        wire.close();
    }

    @Override
    protected WorkspaceFiles files() {
        return files;
    }

    @Override
    protected WorkspaceRef newWorkspace() throws IOException {
        WorkspaceRef ws = WorkspaceRef.local(tmp.resolve("ws-" + UUID.randomUUID()).toString());
        files.ensure(ws);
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
