package com.superagent.worker.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.error.BusyException;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Which Worker a new workspace goes on: the control plane runs nothing itself (v0.4 §2), so always one of the
 * platform's Workers (any company's runs may go there, each under its own directory), none being an error. A Worker can
 * take it when it's connected, not draining, reports a place for workspaces and (when it says which) has the CLI the
 * run needs; of those, ones not busy with another company first (unless none is: v0.4 §5, a Worker without strong
 * isolation runs one company at a time), then the employee's preferred one when it has room (its CLI conversations are
 * still there), otherwise the one with the most room left, which becomes their preferred one.
 */
@Service
public class WorkspacePlacement implements com.superagent.core.worker.CliMachines {

    /** In a Worker's reported info: the protocol it speaks, "major.minor". */
    static final String PROTOCOL = "protocol";
    /** In a Worker's reported info: what may be asked of it beyond the basics. */
    static final String CAPABILITIES = "capabilities";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WorkspacePlacement.class);
    private final java.util.Set<String> warnedOld = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WorkerStore workers;
    private final WorkerRegistry registry;

    public WorkspacePlacement(WorkerStore workers, WorkerRegistry registry) {
        this.workers = workers;
        this.registry = registry;
    }

    private com.superagent.core.worker.WorkerPreferenceStore preferences; // null in tests: none kept
    private WorkerRoom workerRoom; // null in tests: only what runs there counts
    private PersonalWorkerSettings personal; // null in tests: no company allows personal Workers

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPersonal(PersonalWorkerSettings personal) {
        this.personal = personal;
    }

    private org.springframework.beans.factory.ObjectProvider<RunLocations> runLocations; // null in tests: all in the cloud

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRunLocations(org.springframework.beans.factory.ObjectProvider<RunLocations> runLocations) {
        this.runLocations = runLocations;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWorkerRoom(WorkerRoom workerRoom) {
        this.workerRoom = workerRoom;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPreferences(com.superagent.core.worker.WorkerPreferenceStore preferences) {
        this.preferences = preferences;
    }

    /** {@link #place(String, String, String, String)} for no one in particular (the platform's own work). */
    public String place(String area, String id, String cli) {
        return place(area, id, cli, null);
    }

    /**
     * Where a new workspace {@code id} goes, as the text tasks and conversations keep: on a Worker that can run
     * {@code cli} (null: any), under employee {@code user}'s own directory there (v0.4 §3: one per employee and
     * Worker), {@code <the Worker's workspaces>/<company>/<employee>/<area>/<id>}; with no employee (null: no
     * preference either) {@code <company>/<area>/<id>}.
     */
    public String place(String area, String id, String cli, String user) {
        return place(area, id, cli, user, com.superagent.core.worker.WorkerPreferenceStore.CLOUD);
    }

    /**
     * {@link #place(String, String, String, String)} where {@code runOn} says: the platform's Workers ({@code cloud}), or
     * {@code user}'s own computer ({@code my_computer}, v0.4 §5): only a personal Worker of theirs, never anyone else's
     * nor the platform's; none of theirs online that can: a {@link BusyException} saying so.
     */
    public String place(String area, String id, String cli, String user, String runOn) {
        boolean mine = com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(runOn);
        if (mine && user == null) {
            throw new IllegalArgumentException("only an employee's own work runs on their computer");
        }
        List<Worker> theirs = mine ? theirs(user, cli) : List.of();
        List<Worker> free = theirs.stream().filter(w -> !busyWithItsOwner(w)).toList();
        Worker best = (mine ? choose(free, user, runOn) : choose(candidates(cli), user, runOn))
                .orElseThrow(() -> mine ? new MyComputerOfflineException(theirs.isEmpty() ? notOnline(cli) : IN_USE)
                        : new BusyException(noWorker(cli == null ? "" : " " + cli)));
        String base = workspacesOf(best);
        String company = base + "/" + TenantContext.require() + "/";
        return new WorkspaceRef(best.id(), company + (user == null ? "" : person(user) + "/") + area + "/" + id).text();
    }

    private static final java.util.regex.Pattern PLAIN = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    /**
     * An employee's directory name: their username when it's a plain name, else one made from it (any character may be
     * in a username; a path takes only some). The same employee always gets the same one.
     */
    public static String person(String user) {
        if (PLAIN.matcher(user).matches() && !user.contains("..")) {
            return user;
        }
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(user.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "u-" + java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code user}'s own computers in this company that can take a run of {@code cli} now: connected, not draining or
     * removed, reporting a place for workspaces and (when it says which) the CLI; none while the company doesn't allow
     * personal Workers.
     */
    private List<Worker> theirs(String user, String cli) {
        if (personal == null || !personal.allowed()) {
            return List.of();
        }
        String company = TenantContext.require();
        return registry.online().stream()
                .map(workers::find).flatMap(Optional::stream)
                .filter(Worker::personal)
                .filter(w -> company.equals(w.companyId()) && user.equals(w.ownerId()))
                .filter(WorkspacePlacement::takesWork)
                .filter(w -> !reported(w).path("workspaces").asText().isBlank())
                .filter(w -> cli == null || !reported(w).has("clis") || has(reported(w).path("clis"), cli))
                .toList();
    }

    /**
     * The runners (catalog keys: claude, qoder, …) whose programs {@code user}'s own computers online now have: what
     * can run there on their own sign-in, whether or not the company has a key for it.
     */
    public List<String> runnersOnTheirComputer(String user) {
        return runnersOn(theirs(user, null));
    }

    private static List<String> runnersOn(List<Worker> theirs) {
        return com.superagent.core.provider.ProviderCatalog.all().stream()
                .filter(com.superagent.core.provider.ProviderCatalog.Entry::supported)
                .map(com.superagent.core.provider.ProviderCatalog.Entry::key)
                .filter(key -> theirs.stream().anyMatch(w -> has(reported(w).path("clis"), key)))
                .toList();
    }

    /** The workspace is on an employee's computer set to take work only while idle, and it isn't idle now. */
    public boolean heldByItsOwner(String workspace) {
        WorkspaceRef ws = WorkspaceRef.of(workspace);
        return ws != null && !ws.isLocal() && workers.find(ws.worker()).filter(Worker::personal).map(this::busyWithItsOwner)
                .orElse(false);
    }

    static final String IN_USE = "你的电脑正在使用中（设了只在空闲时接活）：等它空闲，或改到云端执行";

    /** Set to take work only while idle, and not idle now (or it can't tell): passed over (v0.4 §7). */
    private boolean busyWithItsOwner(Worker w) {
        return WorkerService.options(workers, w.id()).idleOnly()
                && !Boolean.TRUE.equals(registry.lastBeat(w.id()).map(com.superagent.worker.protocol.Message.Heartbeat::idle).orElse(null));
    }

    private static String notOnline(String cli) {
        return "你的电脑不在线" + (cli == null ? "" : "（或没装 " + cli + "）") + "：打开电脑上的 Worker，或改到云端执行";
    }

    private static String noWorker(String what) {
        return "没有在线的执行机器能跑" + what + "：请在「执行机器」页接入一台，或检查内置 Worker 是否在运行";
    }

    /** A Worker chosen for a coding task: where its clones and worktrees go (text naming it), and its name. */
    public record CodeMachine(String worker, String workRoot, String name, List<String> codeRoots) {
        public CodeMachine(String worker, String workRoot, String name) {
            this(worker, workRoot, name, List.of());
        }
    }

    /**
     * The Worker a coding task's code goes on: one that can run {@code cli} and git. A repository on a machine's own
     * disk ({@code localPath}) isn't on a shared Worker (v0.4 §8): refused.
     */
    public CodeMachine forCode(String localPath, String cli) {
        return forCode(localPath, cli, null);
    }

    /** {@link #forCode(String, String)} for employee {@code user}: their preferred Worker when it has room. */
    public CodeMachine forCode(String localPath, String cli, String user) {
        return forCode(localPath, cli, user, null);
    }

    /**
     * {@link #forCode(String, String, String)} where {@code runOn} says. On {@code user}'s own computer (v0.4 §8) the code
     * goes on theirs: a clone in its workspaces, or their own repository at {@code localPath}, which must be in a
     * directory they let agents use (those are the code directories there). A repository on a computer is only
     * reached there: on the platform's Workers it's refused.
     */
    public CodeMachine forCode(String localPath, String cli, String user, String runOn) {
        if (com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(runOn)) {
            return onTheirComputer(localPath, cli, user);
        }
        if (localPath != null) {
            throw new IllegalArgumentException("本机仓库只能在「我的电脑」上做：把执行位置改成「我的电脑」，或给 git 仓库地址（https://…）");
        }
        String company = TenantContext.require();
        List<Worker> able = registry.online().stream()
                .map(workers::find).flatMap(Optional::stream)
                .filter(WorkspacePlacement::takesWork)
                .filter(x -> !x.personal()) // an employee's own computer takes only what's sent to it (v0.4 §5)
                .filter(x -> !reported(x).path("workspaces").asText().isBlank())
                .filter(x -> cli == null || !reported(x).has("clis") || has(reported(x).path("clis"), cli))
                .filter(x -> !reported(x).has("clis") || has(reported(x).path("clis"), "git"))
                .toList();
        Worker w = choose(able, user).orElseThrow(() -> new BusyException(noWorker("这个编码任务")));
        String base = workspacesOf(w) + "/" + company;
        return new CodeMachine(w.id(), new WorkspaceRef(w.id(), base).text(), w.name());
    }

    private CodeMachine onTheirComputer(String localPath, String cli, String user) {
        if (user == null) {
            throw new IllegalArgumentException("only an employee's own work runs on their computer");
        }
        List<Worker> theirs = theirs(user, cli).stream()
                .filter(x -> !reported(x).has("clis") || has(reported(x).path("clis"), "git")).toList();
        Worker w = choose(theirs, user, com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER)
                .orElseThrow(() -> new MyComputerOfflineException(notOnline(cli)));
        List<String> allowed = new java.util.ArrayList<>();
        reported(w).path("allowedDirs").forEach(d -> allowed.add(d.asText()));
        if (localPath != null && allowed.stream().noneMatch(d -> within(localPath, d))) {
            throw new IllegalArgumentException(localPath + " 不在你电脑上允许 Agent 使用的目录里（"
                    + (allowed.isEmpty() ? "没有设" : String.join("、", allowed))
                    + "）：在电脑上启动 Worker 时用 SUPERAGENT_ALLOWED_DIRS 加上它所在的目录");
        }
        String base = workspacesOf(w) + "/" + TenantContext.require() + "/" + person(user);
        return new CodeMachine(w.id(), new WorkspaceRef(w.id(), base).text(), w.name(), List.copyOf(allowed));
    }

    /** {@code path} is {@code dir} or under it (as written; the repository's real place is checked on the machine). */
    private static boolean within(String path, String dir) {
        String p = path.replace('\\', '/').replaceAll("/+$", ""), d = dir.replace('\\', '/').replaceAll("/+$", "");
        return p.equals(d) || p.startsWith(d + "/");
    }

    /** Where a check of {@code cli} runs: a Worker that can run it and its checks; empty: none can now. */
    @Override
    public Optional<String> forCli(String cli) {
        Optional<Worker> worker = pick(cli);
        if (worker.isPresent() && !has(reported(worker.get()).path(CAPABILITIES), com.superagent.worker.protocol.Capabilities.RUN_SCRATCH)) {
            // Its runs go there, so a check anywhere else would say nothing about them: none until it's upgraded.
            if (warnedOld.add(worker.get().id())) {
                log.warn("Worker {} ({}) can't run a check of a CLI (no {} capability, protocol {}): upgrade it",
                        worker.get().id(), worker.get().name(), com.superagent.worker.protocol.Capabilities.RUN_SCRATCH, reported(worker.get()).path(PROTOCOL).asText("?"));
            }
            return Optional.empty();
        }
        return worker.map(Worker::id);
    }

    /** {@code <its workspaces>/<company>/scratch} on the Worker a run of {@code cli} goes to. */
    @Override
    public Optional<String> scratchRoot(String cli) {
        return forCli(cli).map(machine -> {
            Worker w = workers.find(machine).orElseThrow(() -> new IllegalStateException("no such Worker: " + machine));
            String base = workspacesOf(w) + "/" + TenantContext.require() + "/scratch";
            return new WorkspaceRef(machine, base).text();
        });
    }

    @Override
    public Optional<Scratchspace> scratchFor(String user, String agentId, String cli) {
        Optional<Scratchspace> own = user == null ? Optional.empty() : ownScratch(user);
        RunLocations locations = runLocations == null ? null : runLocations.getIfAvailable();
        boolean mine = locations != null
                && com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(locations.forAgent(user, agentId));
        if (mine && own.isPresent()) {
            return own;
        }
        Optional<String> cloud = scratchRoot(cli);
        return cloud.isPresent() ? cloud.map(root -> new Scratchspace(root, null, List.of())) : own;
    }

    /** A scratch directory on {@code user}'s own computer that can take work now, and the CLIs it has. */
    private Optional<Scratchspace> ownScratch(String user) {
        List<Worker> free = theirs(user, null).stream().filter(w -> !busyWithItsOwner(w)).toList();
        return choose(free, user, com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER).map(w -> new Scratchspace(
                new WorkspaceRef(w.id(), workspacesOf(w) + "/" + TenantContext.require() + "/"
                        + person(user) + "/scratch").text(),
                user, runnersOn(List.of(w))));
    }

    @Override
    public boolean hasProgram(String worker, String program) {
        return registry.link(worker).isPresent()
                && workers.find(worker).map(w -> has(reported(w).path("programs"), program)).orElse(false);
    }

    /**
     * Whether a workspace a conversation or task already has may take its next run: on a Worker that's connected.
     * One on this server (from before the Workers) never may.
     */
    /**
     * Whether {@code workspace} is where {@code user}'s runs that go to {@code runOn} belong: on their own computer for
     * {@code my_computer}, on none of anyone's for the cloud. (Whether it can take runs now is {@link #usable}.)
     */
    public boolean fits(String workspace, String runOn, String user) {
        WorkspaceRef ws = WorkspaceRef.of(workspace);
        boolean mine = com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(runOn);
        if (ws == null || ws.isLocal()) {
            return !mine;
        }
        Optional<Worker> w = workers.find(ws.worker());
        if (w.isEmpty() || !w.get().personal()) {
            return !mine;
        }
        return mine && user != null && user.equals(w.get().ownerId())
                && TenantContext.current().map(c -> c.equals(w.get().companyId())).orElse(false);
    }

    public boolean usable(String workspace) {
        WorkspaceRef ws = WorkspaceRef.of(workspace);
        if (ws == null || ws.isLocal() || registry.link(ws.worker()).isEmpty()) {
            return false;
        }
        // An employee's own computer: only while its company still allows them (turned off: nothing more goes there).
        return workers.find(ws.worker()).filter(Worker::personal)
                .map(w -> personal != null && TenantContext.call(w.companyId(), personal::allowed))
                .orElse(true);
    }

    /** {@code cli}: a CLI, or another program it reports (npx for a connector's server); null: any. */
    private Optional<Worker> pick(String cli) {
        return choose(candidates(cli), null);
    }

    private List<Worker> candidates(String cli) {
        return registry.online().stream()
                .map(workers::find).flatMap(Optional::stream)
                .filter(WorkspacePlacement::takesWork)
                .filter(w -> !w.personal()) // an employee's own computer takes only what's sent to it (v0.4 §5)
                .filter(w -> !reported(w).path("workspaces").asText().isBlank())
                .filter(w -> cli == null || !reported(w).has("clis") || has(reported(w).path("clis"), cli)
                        || has(reported(w).path("programs"), cli))
                .toList();
    }

    /**
     * Of {@code all}, those not busy with another company (all, when every one is): {@code user}'s preferred one when
     * it's among them with room left; otherwise the one with the most room, recorded as their preferred one now.
     */
    private Optional<Worker> choose(List<Worker> all, String user) {
        return choose(all, user, com.superagent.core.worker.WorkerPreferenceStore.CLOUD);
    }

    /** {@code runOn}: which of the employee's preferred Workers counts (one per place their runs go). */
    private Optional<Worker> choose(List<Worker> all, String user, String runOn) {
        List<Worker> free = all.stream().filter(this::freeOfOthers).toList();
        List<Worker> able = free.isEmpty() ? all : free; // all busy with others: the start waits for one
        boolean prefers = user != null && preferences != null;
        if (prefers) {
            Optional<String> preferred = preferences.find(user, runOn);
            Optional<Worker> there = able.stream().filter(w -> preferred.filter(w.id()::equals).isPresent())
                    .filter(w -> room(w) > 0).findFirst();
            if (there.isPresent()) {
                preferences.save(user, runOn, there.get().id(), java.time.Instant.now());
                return there;
            }
        }
        Optional<Worker> best = able.stream().min(mostRoomFirst());
        if (prefers) {
            best.ifPresent(w -> preferences.save(user, runOn, w.id(), java.time.Instant.now()));
        }
        return best;
    }

    /** Whether the current company's run could go on {@code w} now as far as other companies' runs go. */
    private boolean freeOfOthers(Worker w) {
        String company = TenantContext.require();
        Optional<com.superagent.worker.remote.WorkerLink> link = registry.link(w.id());
        if (link.isEmpty()) {
            return true;
        }
        return workerRoom != null ? workerRoom.freeOfOthers(link.get(), w, company)
                : WorkerRoom.mixes(w) || !link.get().runsOtherThan(company);
    }

    /** Places left on it: its capacity less what it runs. */
    private int room(Worker w) {
        return Math.max(1, w.capacity()) - running(w);
    }

    /** What it runs: as its last heartbeat said, or what was started there since, whichever is more. */
    private int running(Worker w) {
        return Math.max(registry.running(w.id()),
                registry.link(w.id()).map(com.superagent.worker.remote.WorkerLink::running).orElse(0));
    }

    /**
     * The one with the most room left first; of equals, the one running least. One with no room left is still taken
     * when none has any: the start then waits for room there ({@link WorkerRoom}).
     */
    private Comparator<Worker> mostRoomFirst() {
        return Comparator.<Worker>comparingInt(w -> -room(w)).thenComparingInt(this::running);
    }

    /** Connected (the caller checked) and neither draining nor revoked. */
    private static boolean takesWork(Worker w) {
        return w.state() != Worker.State.DRAINING && w.state() != Worker.State.REVOKED;
    }

    /**
     * Whether a Worker reported {@code cli}: a runner's name (qoder, deepseek, glm) or a program's. A Worker reports
     * programs, as the catalog names them (qoderclicn, dsh, claude), so a runner's name is looked up there first.
     */
    static boolean has(JsonNode clis, String cli) {
        String program = com.superagent.core.provider.ProviderCatalog.find(cli)
                .map(com.superagent.core.provider.ProviderCatalog.Entry::cli).orElse(cli);
        for (JsonNode c : clis) {
            if (cli.equals(c.asText()) || program.equals(c.asText())) {
                return true;
            }
        }
        return false;
    }

    /** The models its CLIs' accounts may use, as it reported them: every listing CLI's, in order, each once. */
    public static List<String> modelsOn(Worker w) {
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        reported(w).path("models").forEach(list -> list.forEach(m -> all.add(m.asText())));
        return List.copyOf(all);
    }

    /** What {@code user}'s own computers online now say a {@code cli} (catalog key) run there may use. */
    public List<String> modelsOnTheirComputer(String user, String cli) {
        String program = com.superagent.core.provider.ProviderCatalog.find(cli).map(com.superagent.core.provider.ProviderCatalog.Entry::cli)
                .orElse(cli);
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        theirs(user, null).forEach(w -> reported(w).path("models").path(program).forEach(m -> all.add(m.asText())));
        return List.copyOf(all);
    }

    /** The review model {@code user} set on one of their computers online now, if any. */
    public Optional<String> reviewModelOnTheirComputer(String user) {
        return theirs(user, null).stream().map(w -> WorkerService.options(workers, w.id()).reviewModel())
                .filter(m -> m != null && !m.isBlank()).findFirst();
    }

    /**
     * Where {@code w} keeps workspaces, as the workspace texts here write it: with forward slashes, so a Windows
     * computer's {@code C:\Users\…} becomes {@code C:/Users/…}, which Windows takes as well and which joins with "/".
     */
    static String workspacesOf(Worker w) {
        return reported(w).path("workspaces").asText().replace('\\', '/');
    }

    private static JsonNode reported(Worker w) {
        try {
            return w.info() == null ? JSON.createObjectNode() : JSON.readTree(w.info());
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }
}
