package com.superagent.web.worker;

import com.superagent.core.process.ProcessLauncher;
import com.superagent.worker.remote.RemoteProcessLauncher;
import com.superagent.worker.tck.ProcessLauncherContract;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Processes on a Worker connected over the real endpoint meet the same contract as ones started here. */
// Starts a Spring Boot application, which sets up the JVM's one Logback context as it starts: two at once break each
// other (ConcurrentModificationException in LoggerContext). Every test that starts one takes this lock.
@org.junit.jupiter.api.parallel.ResourceLock("spring-boot-logging")
class WebSocketProcessLauncherContractTest extends ProcessLauncherContract {

    @TempDir
    Path tmp;

    @Override
    protected ProcessLauncher launcher() {
        try {
            return new RemoteProcessLauncher(WorkerOverWebSocket.shared().link);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
