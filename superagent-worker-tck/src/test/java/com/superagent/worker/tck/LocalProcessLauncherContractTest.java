package com.superagent.worker.tck;

import com.superagent.core.process.ProcessLauncher;
import com.superagent.runtime.process.LocalProcessLauncher;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Processes started on this machine meet the contract. */
class LocalProcessLauncherContractTest extends ProcessLauncherContract {

    @TempDir
    Path tmp;

    @Override
    protected ProcessLauncher launcher() {
        return new LocalProcessLauncher(null);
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
