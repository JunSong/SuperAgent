package com.superagent.worker.tck;

import com.superagent.core.process.ProcessLauncher;
import com.superagent.worker.remote.RemoteProcessLauncher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Processes started on a Worker through the protocol meet the same contract as ones started here. */
class RemoteProcessLauncherContractTest extends ProcessLauncherContract {

    @TempDir
    Path tmp;

    private final OverTheProtocol wire = new OverTheProtocol();
    private final RemoteProcessLauncher launcher = new RemoteProcessLauncher(wire.link);

    @AfterEach
    void disconnect() {
        wire.close();
    }

    @Override
    protected ProcessLauncher launcher() {
        return launcher;
    }

    @Override
    protected Path newDirectory() throws IOException {
        return Files.createDirectories(tmp.resolve(UUID.randomUUID().toString()));
    }

    @Override
    protected String read(Path dir, String name) throws IOException {
        return Files.readString(dir.resolve(name));
    }
}
