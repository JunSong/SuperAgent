package com.superagent.worker;

import com.superagent.runtime.cli.CliHomes;
import com.superagent.runtime.cli.CliPaths;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.sandbox.RunSandbox;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Starts a Worker:
 * <pre>
 *   SUPERAGENT_WORKER_TOKEN=lwr_… java -jar superagent-worker.jar --server https://superagent.example.com \
 *       [--name build-01] [--labels gpu,linux] [--data-dir ./data] [--sandbox auto|bwrap|docker|off]
 *       [--capacity N] [--cli-login-all-companies false|true] [--scratch-idle-hours 24] [--exit-with PID]
 *       [--allowed-dirs DIR;DIR] [--log-file FILE] [--autostart on|off]
 * </pre>
 * {@code --allowed-dirs} is {@code SUPERAGENT_ALLOWED_DIRS} on the command line; {@code --autostart} (Windows) see
 * {@link Autostart}.
 * The control plane's address may come from {@code SUPERAGENT_CONTROL_URL} instead of {@code --server}.
 * The platform's registration token is needed the first time only: registered, the Worker keeps the credential it was
 * given in {@code <data-dir>/credential} and connects with that. The token comes from the environment, never the
 * command line (which every user of the machine can list). It's a shared Worker: every company's runs may come here,
 * each in its own directories, and with its own CLI config: the machine's own logins ({@code ~/.claude} …) are the
 * operator's, used by every company only with {@code --cli-login-all-companies true} (a machine one person uses alone).
 * The control plane's embedded Worker is given a credential for this start in {@code SUPERAGENT_WORKER_CREDENTIAL}
 * (kept in memory only), and {@code --exit-with} the control plane's pid, so it never outlives it.
 */
public final class WorkerMain {

    private static final Logger log = LoggerFactory.getLogger(WorkerMain.class);

    private WorkerMain() {
    }

    record Options(String server, String name, List<String> labels, Path dataDir, String sandbox,
                   int capacity, boolean cliLoginAllCompanies, long exitWith, Duration workspaceKeep,
                   String allowedDirs, Path logFile, String autostart, boolean autoUpdate) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 4 && SelfUpdate.FINISH.equals(args[0])) {
            SelfUpdate.finishOrExit(args); // the new program, putting itself in place of the one that fetched it
            return;
        }
        Options o = options(args);
        if (o.logFile() != null) {
            Autostart.logTo(o.logFile());
        }
        if (o.autostart() != null) {
            Autostart.apply(o.autostart(), o);
            return;
        }
        String given = System.getenv("SUPERAGENT_WORKER_CREDENTIAL");
        java.nio.channels.FileLock alone = given == null ? Autostart.single(o.dataDir()) : null;
        if (given == null && alone == null) {
            log.info("a Worker already runs on {}: this one stops", o.dataDir());
            return;
        }
        WorkerCredential credential = given != null && !given.isBlank() ? WorkerCredential.of(given.strip())
                : WorkerCredential.load(o.dataDir().resolve("credential"), System.getenv("SUPERAGENT_WORKER_TOKEN"));
        RunSandbox.start(o.sandbox(), o.dataDir());
        // An employee's own computer (bound with a binding code): runs stay where its owner allows, and it says when idle.
        boolean personal = given == null && PersonalMachine.personal(o.dataDir(), System.getenv("SUPERAGENT_WORKER_TOKEN"));
        // ...and runs on the account its CLIs are signed in to there, never a company's (v0.4 §7): the machine's own logins.
        new CliHomes(o.dataDir().resolve("cli-home").toString(), o.cliLoginAllCompanies() || personal);
        CliPaths cliPaths = new CliPaths(o.dataDir().resolve("runtime/node").toString());
        java.net.URI server = WorkerClient.endpoint(o.server());
        WorkerHttp http = new WorkerHttp(server, credential);
        LocalWorkspaceFiles workspaceFiles = new LocalWorkspaceFiles();
        FilesMcp filesMcp = new FilesMcp(http, workspaceFiles);
        java.nio.file.Path workspaces = o.dataDir().resolve("workspaces");
        List<java.nio.file.Path> allowed = new java.util.ArrayList<>(List.of(workspaces.toAbsolutePath().normalize()));
        allowed.addAll(PersonalMachine.allowedDirs(o.allowedDirs()));
        java.time.Duration idleAfter = PersonalMachine.idleAfter(System.getenv("SUPERAGENT_IDLE_MINUTES"));
        java.util.Map<String, Object> info = new java.util.LinkedHashMap<>(MachineReport.of(o, cliPaths));
        if (personal) {
            PersonalMachine.announce(allowed);
            info.put("allowedDirs", allowed.stream().map(Object::toString).toList());
            info.put("idleKnown", PersonalMachine.idle(idleAfter) != null);
        }
        // Replaces itself with the program the control plane carries, if it runs from one; never the control plane's own
        // embedded Worker (started with its credential), which comes and goes with that server.
        java.nio.file.Path program = o.autoUpdate() && given == null && o.exitWith() == 0 ? SelfUpdate.runningJar().orElse(null) : null;
        if (program != null) {
            SelfUpdate.sweep(o.dataDir(), program);
            String build = SelfUpdate.build(program);
            if (build != null) {
                info.put("build", build);
            }
        }
        java.util.concurrent.atomic.AtomicReference<WorkerSession> made = new java.util.concurrent.atomic.AtomicReference<>();
        // The model gateway (12-06): keys are asked for per call over whichever connection is up. Not on an employee's
        // own computer, whose runs use its own sign-ins (v0.4 §7).
        com.superagent.worker.gateway.AskedKeys keys = new com.superagent.worker.gateway.AskedKeys(m -> {
            WorkerSession s = made.get();
            if (s == null) {
                throw new IllegalStateException("not connected to the control plane");
            }
            s.sendNow(m);
        });
        com.superagent.worker.gateway.ModelGateway gateway = personal ? null : com.superagent.worker.gateway.ModelGateway.start(keys);
        egress(personal, o.server(), filesMcp, gateway);
        WorkerClient client = new WorkerClient(server, credential, o.name(), o.labels(), info, () -> {
            WorkerSession session = new WorkerSession(new LocalProcessLauncher(cliPaths), workspaceFiles);
            session.http(http);
            session.filesMcp(filesMcp);
            if (gateway != null) {
                session.gateway(gateway.address(), keys);
            }
            session.workspaces(workspaces);
            session.spools(o.dataDir().resolve("spool"));
            if (personal) {
                session.confineTo(allowed);
                session.idleWith(() -> PersonalMachine.idle(idleAfter));
            }
            made.set(session);
            return session;
        });
        SelfUpdate update = new SelfUpdate(program, o.dataDir(), args, http,
                () -> made.get() == null ? 0 : made.get().running(), client::close);
        client.onUpdate(update::offer);
        sweepScratch(new ScratchSweeper(workspaces, o.workspaceKeep(), dir -> made.get() != null && made.get().inUse(dir)));
        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            client.close();
            stop.countDown();
        }));
        if (o.exitWith() > 0) {
            ProcessHandle.of(o.exitWith()).ifPresentOrElse(
                    parent -> parent.onExit().thenRun(() -> {
                        log.info("the control plane ({}) is gone: stopping", o.exitWith());
                        System.exit(0); // the shutdown hook ends the runs
                    }),
                    () -> System.exit(0));
        }
        log.info("SuperAgent Worker {} ({}) connecting to {}", MachineReport.version(), o.name(), o.server());
        client.start();
        if (!client.awaitRegistered(Duration.ofSeconds(30))) {
            log.warn("not registered yet with {}: still trying", o.server());
        }
        stop.await();
        if (alone != null) {
            alone.release(); // held to here: one Worker per data directory while it runs
        }
    }

    /**
     * The way out of this Worker's runs (12-06 §6.3): the egress proxy, and the Worker's own ports they may reach. An
     * employee's own computer keeps its own network as it is; only in a container, which has no network of its own,
     * do its runs go through the proxy, which lets them anywhere.
     */
    private static void egress(boolean personal, String controlUrl, FilesMcp filesMcp,
                               com.superagent.worker.gateway.ModelGateway gateway) throws java.io.IOException {
        com.superagent.runtime.sandbox.Sandbox sandbox = RunSandbox.current();
        if (personal && !"docker".equals(sandbox.isolation())) {
            return;
        }
        com.superagent.worker.egress.EgressPolicy policy = personal ? com.superagent.worker.egress.EgressPolicy.of("*", null)
                : com.superagent.worker.egress.EgressPolicy.of(System.getenv("SUPERAGENT_EGRESS_ALLOW"), controlUrl);
        com.superagent.worker.egress.EgressProxy proxy = com.superagent.worker.egress.EgressProxy.start(policy);
        java.util.Set<Integer> ports = new java.util.HashSet<>(List.of(proxy.port(), filesMcp.port()));
        if (gateway != null) {
            ports.add(java.net.URI.create(gateway.address()).getPort());
        }
        sandbox.egress(new com.superagent.runtime.sandbox.Sandbox.Egress(proxy.address(), ports));
    }

    /** Hourly, from a minute after the start; a sweep that fails is tried again the next hour. */
    private static void sweepScratch(ScratchSweeper sweeper) {
        java.util.concurrent.ScheduledExecutorService timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "scratch-sweeper");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                sweeper.sweep();
            } catch (RuntimeException e) {
                log.warn("scratch sweep failed: {}", e.toString()); // a background loop: thrown, it would stop for good
            }
        }, 1, 60, java.util.concurrent.TimeUnit.MINUTES);
    }

    static Options options(String[] args) throws Exception {
        return options(args, System.getenv("SUPERAGENT_CONTROL_URL"));
    }

    /** {@code controlUrl}: the control plane's address from the environment (v0.4 §10), unless --server says one. */
    static Options options(String[] args, String controlUrl) throws Exception {
        String server = controlUrl == null || controlUrl.isBlank() ? null : controlUrl.strip(), name = InetAddress.getLocalHost().getHostName(), sandbox = "auto";
        int capacity = 0;
        boolean allCompanies = false;
        long exitWith = 0;
        String allowedDirs = System.getenv("SUPERAGENT_ALLOWED_DIRS"), autostart = null;
        boolean autoUpdate = true;
        Path logFile = null;
        long keepDays = ScratchSweeper.EMPLOYEE_MIN.toDays();
        List<String> labels = List.of();
        Path data = Path.of("data");
        for (int i = 0; i + 1 < args.length; i += 2) {
            String v = args[i + 1];
            switch (args[i]) {
                case "--server" -> server = v;
                case "--name" -> name = v;
                case "--labels" -> labels = Arrays.stream(v.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
                case "--data-dir" -> data = Path.of(v);
                case "--sandbox" -> sandbox = v;
                case "--capacity" -> capacity = Integer.parseInt(v);
                case "--cli-login-all-companies" -> allCompanies = Boolean.parseBoolean(v);
                case "--exit-with" -> exitWith = Long.parseLong(v);
                case "--workspace-keep-days" -> keepDays = Long.parseLong(v);
                case "--allowed-dirs" -> allowedDirs = v;
                case "--log-file" -> logFile = Path.of(v).toAbsolutePath().normalize();
                case "--autostart" -> autostart = v.strip().toLowerCase(java.util.Locale.ROOT);
                case "--auto-update" -> autoUpdate = Boolean.parseBoolean(v);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        if (args.length % 2 != 0) {
            throw new IllegalArgumentException("every option takes a value: " + args[args.length - 1]);
        }
        if (server == null) {
            throw new IllegalArgumentException("the control plane's address is required: --server or SUPERAGENT_CONTROL_URL");
        }
        return new Options(server, name, labels, data.toAbsolutePath().normalize(), sandbox, capacity,
                allCompanies, exitWith, Duration.ofDays(keepDays), allowedDirs, logFile, autostart, autoUpdate);
    }
}
