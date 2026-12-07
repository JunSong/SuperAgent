package com.superagent.worker.hub;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The Worker a single-machine install runs on (v0.4 §2): a child process the control plane starts once its web server
 * is up, connecting to it over the loopback address with a credential made for this start. Started again a few
 * seconds after it exits unexpectedly; ended after the task turns have finished on shutdown. The only process the
 * control plane starts itself.
 */
@Component
public class EmbeddedWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedWorker.class);
    static final long FIRST_BACKOFF_SECONDS = 2;
    private static final Duration RAN_LONG_ENOUGH = Duration.ofMinutes(1);
    private static final long MAX_BACKOFF_SECONDS = 30;
    /** The control plane's own secrets: the Worker and the runs it starts never need them. */
    private static final List<String> NOT_PASSED_ON = List.of("SUPERAGENT_STORAGE_", "SPRING_", "SUPERAGENT_WORKER_TOKEN");

    private final WorkerService workers;
    private final boolean enabled;
    private final String binary;
    private final Path dataDir;
    private final String sandbox;
    private final boolean cliLoginAllCompanies;
    /** The web server's event comes before this bean's start: what the loop watches is only the stop. */
    private volatile boolean stopping;
    private volatile boolean running;
    private volatile Process process;
    private volatile Thread supervisor;

    public EmbeddedWorker(WorkerService workers,
                          @Value("${superagent.worker.embedded:true}") boolean enabled,
                          @Value("${superagent.worker.binary:}") String binary,
                          @Value("${superagent.worker.data-dir:./data}") String dataDir,
                          @Value("${superagent.worker.sandbox:auto}") String sandbox,
                          @Value("${superagent.provider.cli-login-all-companies:false}") boolean cliLoginAllCompanies) {
        this.workers = workers;
        this.enabled = enabled;
        this.binary = binary == null ? "" : binary.strip();
        this.dataDir = Path.of(dataDir).toAbsolutePath().normalize();
        this.sandbox = sandbox;
        this.cliLoginAllCompanies = cliLoginAllCompanies;
    }

    @EventListener
    public void webServerUp(WebServerInitializedEvent event) {
        if (event.getApplicationContext().getServerNamespace() != null || !enabled || supervisor != null) {
            return; // a management server's port, turned off, or started already
        }
        if (binary.isEmpty()) {
            log.warn("superagent.worker.binary isn't set: no embedded Worker, so runs need a Worker registered on the "
                    + "Workers page");
            return;
        }
        if (!Files.isRegularFile(Path.of(binary))) {
            throw new IllegalStateException("superagent.worker.binary: no Worker program at " + binary);
        }
        startOn(event.getWebServer().getPort());
    }

    void startOn(int port) {
        Thread t = Thread.ofPlatform().daemon().name("embedded-worker").unstarted(() -> supervise(port));
        supervisor = t;
        t.start();
    }

    /** Runs it, and again after it exits (unless stopping): 2, 4 … 30 s later, from 2 again once a run lasted. */
    private void supervise(int port) {
        long backoff = FIRST_BACKOFF_SECONDS;
        while (!stopping) {
            Instant started = Instant.now();
            try {
                Optional<String> credential = workers.embeddedCredential();
                if (credential.isEmpty()) {
                    log.warn("the embedded Worker was revoked on the Workers page: not starting it");
                    return;
                }
                Process p = start(port, credential.get());
                process = p;
                int code = p.waitFor();
                if (stopping) {
                    return;
                }
                if (Duration.between(started, Instant.now()).compareTo(RAN_LONG_ENOUGH) > 0) {
                    backoff = FIRST_BACKOFF_SECONDS;
                }
                log.warn("the embedded Worker exited ({}): starting it again in {}s", code, backoff);
            } catch (InterruptedException e) {
                return; // stopping
            } catch (IOException | RuntimeException e) {
                log.error("could not start the embedded Worker ({}): trying again in {}s", e.getMessage(), backoff);
            }
            try {
                TimeUnit.SECONDS.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(MAX_BACKOFF_SECONDS, backoff * 2);
        }
    }

    private Process start(int port, String credential) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command(port));
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> NOT_PASSED_ON.stream().anyMatch(k::startsWith));
        env.put("SUPERAGENT_WORKER_CREDENTIAL", credential);
        pb.inheritIO();
        log.info("starting the embedded Worker: {}", binary);
        return pb.start();
    }

    List<String> command(int port) {
        List<String> cmd = new ArrayList<>();
        if (binary.endsWith(".jar")) {
            cmd.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar"));
        }
        cmd.addAll(List.of(binary,
                "--server", "http://127.0.0.1:" + port,
                "--name", "内置 Worker",
                "--data-dir", dataDir.toString(),
                "--sandbox", sandbox,
                "--cli-login-all-companies", String.valueOf(cliLoginAllCompanies),
                "--exit-with", String.valueOf(ProcessHandle.current().pid())));
        return cmd;
    }

    @Override
    public void start() {
        running = true;
    }

    /** Asks it to stop (it ends its runs), forced after a while. */
    @Override
    public void stop() {
        stopping = true;
        running = false;
        Thread t = supervisor;
        if (t != null) {
            t.interrupt();
        }
        Process p = process;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(15, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** After the task turns (TaskShutdown) have finished, which run on it. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 2;
    }
}
