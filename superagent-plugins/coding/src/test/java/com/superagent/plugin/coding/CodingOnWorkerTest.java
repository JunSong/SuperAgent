package com.superagent.plugin.coding;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.process.Processes;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.runtime.workspace.Workspaces;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.hub.Routing;
import com.superagent.worker.hub.WorkerConnection;
import com.superagent.worker.hub.WorkerRegistry;
import com.superagent.worker.hub.WorkerService;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A coding task's code on a Worker: its repository found there, its worktree made there, the work committed, diffed
 * and merged back there, every git command and file call going over the protocol. (The Worker is in this JVM, on this
 * machine, so the result is checked on disk.)
 */
@Isolated // puts the routing in front of the process-wide launcher and files
@DisabledOnOs(OS.WINDOWS)
class CodingOnWorkerTest {

    @TempDir
    Path tmp;

    private static String sh(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(String.join(" ", cmd) + ": " + out).isZero();
        return out;
    }

    /** One Worker, registered and connected in memory, reporting where its workspaces and allowed code are. */
    private static String online(WorkerRegistry registry, Path workspaces, Path codeDir) throws Exception {
        WorkerStore store = new MemoryStore();
        WorkerService service = new WorkerService(store, registry);
        String token = TenantContext.call(com.superagent.core.tenant.Company.DEFAULT_ID, () -> service.newToken("Default", "root").secret());
        WorkerConnection conn = new WorkerConnection(service.authenticate(token).orElseThrow(), service, registry);
        WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        Loopback.Pair pair = Loopback.join(conn, machine);
        conn.attach(pair.a());
        machine.attach(pair.b());
        pair.b().send(new Message.Register("w", Wire.MAJOR, Wire.MINOR, List.of(),
                Map.of("workspaces", workspaces.toString(), "codeDirs", List.of(codeDir.toString()))));
        for (int i = 0; i < 500 && registry.online().isEmpty(); i++) {
            Thread.sleep(10);
        }
        return registry.online().get(0);
    }

    @Test
    void aLocalRepositoryOnAWorkerIsWorkedOnAndMergedBackThere() throws Exception {
        Path code = Files.createDirectories(tmp.resolve("code"));
        Path repo = Files.createDirectories(code.resolve("app"));
        sh(repo, "git", "init", "-q");
        sh(repo, "git", "symbolic-ref", "HEAD", "refs/heads/main");
        Files.writeString(repo.resolve("README.md"), "app\n");
        sh(repo, "git", "add", "-A");
        sh(repo, "git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "init");

        try (WorkerRegistry registry = new WorkerRegistry()) {
            String worker = online(registry, tmp.resolve("ws"), code);
            Routing routing = new Routing(registry, new com.superagent.worker.hub.HttpTransfers());
            Processes.use(routing.launcher());
            Workspaces.use(routing.files());
            try {
                TenantContext.callChecked("acme", () -> {
                    CodingState s = new CodingState();
                    s.mode = "local";
                    s.repo = repo.toString();
                    s.machine = worker;
                    Workspace ws = new Workspace(new Git(Map.of()));
                    ws.resolve(s, null, List.of(code));
                    assertThat(s.repoRoot).isEqualTo("worker:" + worker + ":" + repo.toRealPath());
                    assertThat(s.baseBranch).isEqualTo("main");

                    s.branch = "agent/t1";
                    Path dir = ws.provision(s, Machines.on(worker, tmp.resolve("ws/acme").toString()), "t1", Map.of());
                    assertThat(s.dir).startsWith("worker:" + worker + ":");
                    Path onDisk = Path.of(Machines.abs(dir));
                    assertThat(onDisk.resolve(".git")).isRegularFile(); // a worktree of the repository, made there

                    Files.writeString(onDisk.resolve("feature.txt"), "hello from the task\n");
                    assertThat(ws.commitAll(s, "add feature")).isTrue();
                    assertThat(ws.diff(s, 10_000)).contains("hello from the task");
                    assertThat(ws.writeReviewDiff(s, s.baseSha)).isPositive();

                    Workspace.Merge m = ws.mergeLocal(s, "deliver t1", () -> true);
                    assertThat(m.problem()).isNull();
                    assertThat(Files.readString(repo.resolve("feature.txt"))).isEqualTo("hello from the task\n");
                    return null;
                });
            } finally {
                Processes.use(Processes.local());
                Workspaces.use(Workspaces.local());
            }
        }
    }

    /** The store, in memory, scoped by company. */
    /** The store, in memory: what registering and connecting need. */
    private static final class MemoryStore implements WorkerStore {
        private final java.util.Map<String, String> options = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public java.util.Optional<String> options(String id) { return java.util.Optional.ofNullable(options.get(id)); }
        @Override public void setOptions(String id, String o) { options.put(id, o); }

        private final Map<String, Worker> workers = new ConcurrentHashMap<>();
        private final Map<String, String> credentials = new ConcurrentHashMap<>();

        @Override public void create(Worker w, String hash) { workers.put(w.id(), w); credentials.put(hash, w.id()); }
        @Override public Optional<Worker> find(String id) { return Optional.ofNullable(workers.get(id)); }
        @Override public List<Worker> list() { return List.copyOf(workers.values()); }
        @Override public void setCredential(String id, String hash) {
            credentials.values().removeIf(id::equals);
            credentials.put(hash, id);
        }
        @Override public Optional<Worker> byCredentialHash(String hash) {
            return Optional.ofNullable(credentials.get(hash)).map(workers::get);
        }
        @Override public void setState(String id, Worker.State state) { workers.computeIfPresent(id, (k, w) -> w.withState(state)); }
        @Override public void registered(String id, String name, String isolation, int capacity, String version, String info,
                                         Instant at) {
            workers.computeIfPresent(id, (k, w) -> new Worker(id, w.kind(), name, isolation, capacity, w.state(), version, info,
                    at, w.createdAt()));
        }
        @Override public void seen(String id, Instant at) { }
        @Override public void delete(String id) { workers.remove(id); credentials.values().removeIf(id::equals); }
        private final java.util.Map<String, com.superagent.core.worker.RegistrationToken> tokens =
                new java.util.concurrent.ConcurrentHashMap<>();
        @Override public java.util.List<com.superagent.core.worker.RegistrationToken> registrationTokens() {
            return java.util.List.copyOf(tokens.values());
        }
        @Override public Optional<com.superagent.core.worker.RegistrationToken> registrationToken(String id) {
            return Optional.ofNullable(tokens.get(id));
        }
        @Override public Optional<com.superagent.core.worker.RegistrationToken> enabledRegistrationTokenByHash(String hash) {
            return tokens.values().stream().filter(t -> !t.disabled() && t.tokenHash().equals(hash)).findFirst();
        }
        @Override public void createRegistrationToken(com.superagent.core.worker.RegistrationToken t) { tokens.put(t.id(), t); }
        @Override public void updateRegistrationToken(String id, String name, boolean disabled) {
            tokens.computeIfPresent(id, (k, t) -> new com.superagent.core.worker.RegistrationToken(t.id(), name,
                    t.tokenHash(), disabled, t.createdBy(), t.createdAt(), t.lastUsedAt(), t.companyId()));
        }
        @Override public void deleteRegistrationToken(String id) { tokens.remove(id); }
        @Override public void registrationTokenUsed(String id, Instant at) {
            tokens.computeIfPresent(id, (k, t) -> t.usedAt(at));
        }
    }
}
