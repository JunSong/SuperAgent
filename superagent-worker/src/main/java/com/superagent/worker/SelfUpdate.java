package com.superagent.worker;

import com.superagent.core.process.LaunchSpec;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.worker.protocol.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/**
 * The Worker replacing itself with the program the control plane carries ({@link Message.Update}), so a release
 * reaches every computer without anyone copying a jar. Only once none of its runs is going: a run is never cut off.
 * <ol>
 *   <li>Fetched into {@code <data-dir>/update/} with its own credential and checked against the sha256 it was given.</li>
 *   <li>macOS / Linux: the file it runs from is swapped at once (a running jar may be), the new program started from
 *       it, and this one exits non-zero. Started by hand, the new one goes on; under systemd / launchd, which may end
 *       it with this one, the manager starts the file again, the new program by then. One per data directory either way
 *       (its lock). Whether a manager is there isn't guessed: its variables leak into whole login sessions (WSL).</li>
 *   <li>Windows, which locks a running jar: the new program is started with {@code --finish-update}; it waits for this
 *       one to exit, copies itself over the file this one ran from and starts again from there, so the sign-in entry
 *       and the command people use stay right.</li>
 * </ol>
 */
final class SelfUpdate {

    private static final Logger log = LoggerFactory.getLogger(SelfUpdate.class);
    static final String FINISH = "--finish-update";
    static final String AFTER = "--after-pid";
    /** Exit status a service manager starts it again on (EX_TEMPFAIL: under Restart=on-failure too). */
    static final int RESTART = 75;
    private static final Duration IDLE_CHECK = Duration.ofSeconds(15);

    private final Path jar;
    private final Path dir;
    private final String[] args;
    private final WorkerHttp http;
    private final IntSupplier running;
    private final Runnable disconnect;
    private final AtomicBoolean busy = new AtomicBoolean();

    /**
     * {@code jar}: the program file it runs from (null: not from one, so it never replaces itself); {@code args}: what
     * it was started with, to start the new one alike; {@code running}: its runs going now; {@code disconnect}: leave
     * the control plane for good, before it goes.
     */
    SelfUpdate(Path jar, Path dataDir, String[] args, WorkerHttp http, IntSupplier running, Runnable disconnect) {
        this.jar = jar;
        this.dir = dataDir.resolve("update");
        this.args = args.clone();
        this.http = http;
        this.running = running;
        this.disconnect = disconnect;
    }

    /** The program file this JVM runs from ({@code java -jar x.jar}); empty when started some other way (a build, tests). */
    static Optional<Path> runningJar() {
        String cp = System.getProperty("java.class.path", "");
        if (cp.contains(java.io.File.pathSeparator) || !cp.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return Optional.empty();
        }
        Path p = Path.of(cp).toAbsolutePath().normalize();
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** The sha256 of the program it runs, for its register info; null when it doesn't run from one. */
    static String build(Path jar) {
        if (jar == null) {
            return null;
        }
        try {
            return sha256(jar);
        } catch (IOException e) {
            log.warn("cannot read {} to report its build: {}", jar, e.getMessage());
            return null;
        }
    }

    /** What the control plane offered; fetched and put in place in the background. A second offer meanwhile waits. */
    void offer(Message.Update u) {
        if (jar == null) {
            log.info("an update is offered, but this Worker doesn't run from a program file: not replacing itself");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("self-update").start(() -> {
            try {
                Path fetched = fetch(u);
                awaitIdle();
                log.info("updating to {} now that no run is going", u.sha256().substring(0, 12));
                disconnect.run();
                replace(fetched);
            } catch (IOException | RuntimeException e) {
                log.warn("update to {} not done: {}", u.sha256(), e.getMessage());
                busy.set(false); // offered again on the next connection
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    Path fetch(Message.Update u) throws IOException {
        Files.createDirectories(dir);
        Path part = dir.resolve("superagent-worker-" + u.sha256().substring(0, 16) + ".part");
        Path done = dir.resolve("superagent-worker-" + u.sha256().substring(0, 16) + ".jar");
        try (InputStream in = http.get(u.path()); OutputStream out = Files.newOutputStream(part)) {
            in.transferTo(out);
        }
        String got = sha256(part);
        if (!got.equalsIgnoreCase(u.sha256()) || Files.size(part) != u.size()) {
            Files.deleteIfExists(part);
            throw new IOException("the fetched program doesn't match what was offered (sha256 " + got + ")");
        }
        Files.move(part, done, StandardCopyOption.REPLACE_EXISTING);
        return done;
    }

    private void awaitIdle() throws InterruptedException {
        while (running.getAsInt() > 0) {
            Thread.sleep(IDLE_CHECK.toMillis());
        }
    }

    private void replace(Path fetched) throws IOException {
        if (!Autostart.windows()) {
            Path next = jar.resolveSibling(jar.getFileName() + ".next");
            Files.copy(fetched, next, StandardCopyOption.REPLACE_EXISTING);
            Files.move(next, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.deleteIfExists(fetched);
            List<String> argv = java(jar);
            argv.addAll(Arrays.asList(args));
            start(argv);
            log.info("replaced {} and started it: this one stops", jar);
            System.exit(RESTART);
        }
        List<String> argv = java(fetched);
        argv.addAll(List.of(FINISH, jar.toString(), AFTER, Long.toString(ProcessHandle.current().pid())));
        argv.addAll(Arrays.asList(args));
        start(argv);
        log.info("started the new program: this one stops");
        System.exit(0);
    }

    /**
     * {@code --finish-update <file> --after-pid <pid> <its options>}, run from the fetched program: once the old one has
     * exited, this program goes over {@code file} and is started from there with the old one's options.
     */
    static void finish(String[] argv) throws IOException, InterruptedException {
        Path target = Path.of(argv[1]);
        long pid = Long.parseLong(argv[3]);
        String[] rest = Arrays.copyOfRange(argv, 4, argv.length);
        Optional<ProcessHandle> old = ProcessHandle.of(pid);
        if (old.isPresent()) {
            try {
                old.get().onExit().get(60, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                log.warn("the old Worker ({}) hasn't exited: going on", pid);
            }
        }
        Path self = runningJar().orElseThrow(() -> new IllegalStateException("not running from a program file"));
        Path from = self;
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                Path next = target.resolveSibling(target.getFileName() + ".next");
                Files.copy(self, next, StandardCopyOption.REPLACE_EXISTING);
                Files.move(next, target, StandardCopyOption.REPLACE_EXISTING);
                from = target;
                break;
            } catch (IOException e) { // Windows may hold the old file a moment after its process is gone
                if (attempt == 10) {
                    log.warn("cannot replace {} ({}): running from {} this time", target, e.getMessage(), self);
                }
                Thread.sleep(1000);
            }
        }
        List<String> command = java(from);
        command.addAll(Arrays.asList(rest));
        start(command);
    }

    static void finishOrExit(String[] argv) {
        try {
            for (int i = 4; i + 1 < argv.length; i += 2) {
                if ("--log-file".equals(argv[i])) {
                    Autostart.logTo(Path.of(argv[i + 1])); // started with no window: say what happened where it logs
                }
            }
            finish(argv);
        } catch (Exception e) {
            log.error("finishing the update failed: {}", e.toString());
            System.exit(1);
        }
    }

    /** The java this one runs on, with its JVM options, running {@code program}. */
    private static List<String> java(Path program) {
        List<String> c = new ArrayList<>();
        c.add(ProcessHandle.current().info().command().orElse("java"));
        c.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        c.addAll(List.of("-jar", program.toString()));
        return c;
    }

    /** Started on its own: outlives this process, with this one's whole environment. */
    private static void start(List<String> argv) throws IOException {
        new LocalProcessLauncher(null).launch(LaunchSpec.of(argv, Path.of(System.getProperty("user.dir")))
                .inheritEnv(true).stdout(LaunchSpec.Output.DISCARD).stderr(LaunchSpec.Output.DISCARD).tracked(false));
    }

    /** Fetched programs no longer needed: everything in update/ but the file this one runs from. */
    static void sweep(Path dataDir, Path running) {
        Path dir = dataDir.resolve("update");
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var files = Files.list(dir)) {
            files.filter(f -> !f.toAbsolutePath().normalize().equals(running)).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    log.debug("cannot remove {}: {}", f, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.debug("cannot list {}: {}", dir, e.getMessage());
        }
    }

    static String sha256(Path file) throws IOException {
        java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                digest.update(buf, 0, n);
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
}
