package com.superagent.worker.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;
import java.util.Map;

/**
 * One message between the control plane and a Worker, as JSON with its kind in {@code type}. Each method of the two
 * interfaces a Worker stands in for (ProcessLauncher, WorkspaceFiles) is one request here, so the protocol is those
 * interfaces carried over a wire; the rest belongs to the connection itself. Byte content travels base64-encoded.
 * The schema every Worker implements is {@code worker-protocol.schema.json} next to this class.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = Message.Register.class, name = "register"),
        @JsonSubTypes.Type(value = Message.Registered.class, name = "registered"),
        @JsonSubTypes.Type(value = Message.Refused.class, name = "refused"),
        @JsonSubTypes.Type(value = Message.Heartbeat.class, name = "heartbeat"),
        @JsonSubTypes.Type(value = Message.Resume.class, name = "resume"),
        @JsonSubTypes.Type(value = Message.ProcStart.class, name = "proc.start"),
        @JsonSubTypes.Type(value = Message.ProcAccepted.class, name = "proc.accepted"),
        @JsonSubTypes.Type(value = Message.ProcRejected.class, name = "proc.rejected"),
        @JsonSubTypes.Type(value = Message.ProcStdin.class, name = "proc.stdin"),
        @JsonSubTypes.Type(value = Message.ProcOutput.class, name = "proc.output"),
        @JsonSubTypes.Type(value = Message.ProcAck.class, name = "proc.ack"),
        @JsonSubTypes.Type(value = Message.ProcExit.class, name = "proc.exit"),
        @JsonSubTypes.Type(value = Message.ProcTerminate.class, name = "proc.terminate"),
        @JsonSubTypes.Type(value = Message.ProcKill.class, name = "proc.kill"),
        @JsonSubTypes.Type(value = Message.ProcReplay.class, name = "proc.replay"),
        @JsonSubTypes.Type(value = Message.WsCall.class, name = "ws.call"),
        @JsonSubTypes.Type(value = Message.WsResult.class, name = "ws.result"),
        @JsonSubTypes.Type(value = Message.UserDrop.class, name = "user.drop"),
        @JsonSubTypes.Type(value = Message.GatewayKeyAsk.class, name = "gateway.key.ask"),
        @JsonSubTypes.Type(value = Message.GatewayKey.class, name = "gateway.key"),
        @JsonSubTypes.Type(value = Message.GatewayUsed.class, name = "gateway.used"),
        @JsonSubTypes.Type(value = Message.Update.class, name = "update"),
})
@JsonInclude(JsonInclude.Include.NON_NULL)
public sealed interface Message {

    // --- the connection ---

    /**
     * The Worker's first message: what it calls itself, which protocol it speaks, and (since 1.2) what it reports about
     * its machine: the CLIs it has, the code directories it allows, how many runs it takes at once. Who it is comes from
     * the token it connected with, never from here.
     */
    record Register(String worker, int major, int minor, List<String> labels, Map<String, Object> info) implements Message {
    }

    /**
     * Control plane → Worker, after {@link Registered} (1.19): the program it carries isn't the one this Worker runs
     * (its register info's {@code build}). The Worker fetches it once from {@code path} with its own credential (as a
     * transfer), checks it against {@code sha256}, and, once no run of its own is going, starts it in its place.
     * A Worker that doesn't replace itself ignores it.
     */
    record Update(String path, String sha256, long size) implements Message {
    }

    /** Accepted, with the timings the Worker keeps to. */
    record Registered(int major, int minor, int heartbeatSeconds, int graceSeconds, String workerId, String credential)
            implements Message {
        /** To a Worker that connected with its own credential: nothing new to keep. */
        public Registered(int major, int minor, int heartbeatSeconds, int graceSeconds) {
            this(major, minor, heartbeatSeconds, graceSeconds, null, null);
        }
    }

    /**
     * Not accepted (an incompatible major version, an unknown Worker); the connection closes after it. Since 1.11 also
     * at any time with {@code revoked}: the operator revoked this Worker, so it ends its runs now and stops connecting.
     */
    record Refused(ErrorBody error) implements Message {
    }

    /**
     * Since 1.2. The Worker is there, sent every {@code heartbeatSeconds}; {@code running}: its processes now. Since 1.10
     * also its machine's load, each null when it can't tell: {@code cpu} the share of CPU in use (0 to 1), memory and
     * its workspaces' disk in bytes. Since 1.15 {@code idle}, from an employee's own computer: no keyboard or mouse use
     * for a while and on mains power (null: it can't tell, or isn't anyone's own).
     */
    record Heartbeat(int running, Double cpu, Long memoryFree, Long memoryTotal, Long diskFree, Long diskTotal, Boolean idle)
            implements Message {
        public Heartbeat(int running) {
            this(running, null, null, null, null, null, null);
        }

        public Heartbeat(int running, Double cpu, Long memoryFree, Long memoryTotal, Long diskFree, Long diskTotal) {
            this(running, cpu, memoryFree, memoryTotal, diskFree, diskTotal, null);
        }
    }

    /**
     * Since 1.3. Right after registering again within {@code graceSeconds} of a drop: the runs it still has (running,
     * or ended within the grace). It then sends again what wasn't acknowledged, and those runs' exits; a run the
     * control plane had that isn't listed ended unseen (its outcome is unknown).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    record Resume(List<String> runs, List<Held> held) implements Message {
        /** Since 1.18 {@code held}: whose each of those runs is, and whether its whole output can be sent again. */
        public Resume {
            runs = runs == null ? List.of() : List.copyOf(runs);
            held = held == null ? List.of() : List.copyOf(held);
        }

        public Resume(List<String> runs) {
            this(runs, List.of());
        }
    }

    /**
     * Since 1.18. A run the Worker still has: its company, and whether it kept all its output ({@code replayable}), so
     * that a control plane that restarted can take it back with {@code proc.replay} from the start.
     */
    record Held(String run, String company, boolean replayable) {
    }

    /**
     * Since 1.18. Control plane → Worker: send this run's output after {@code fromSeq} again, in order, and its exit
     * if it has ended, then go on as before. Taking back a run after a restart: from 0, all of it.
     */
    record ProcReplay(String run, long fromSeq) implements Message {
    }

    // --- ProcessLauncher ---

    /** Start a process; {@code run} is the idempotency key: a second start of the same run is rejected, never run. */
    record ProcStart(String run, ProcSpec spec) implements Message {
    }

    /** Started. */
    record ProcAccepted(String run, long pid) implements Message {
    }

    /** Not started, and never will be under this run id (the launcher's IOException). */
    record ProcRejected(String run, ErrorBody error) implements Message {
    }

    /** Bytes for the process's standard input; {@code close} ends it (after {@code data}, if any). */
    record ProcStdin(String run, String data, boolean close) implements Message {
    }

    /** Output, numbered per run from 1 without gaps or repeats across both streams. */
    record ProcOutput(String run, Stream stream, long seq, String data) implements Message {
    }

    /** The control plane has every output up to {@code seq}: the Worker may let go of it. */
    record ProcAck(String run, long seq) implements Message {
    }

    /** Ended, sent after all of its output ({@code lastSeq}); {@code incomplete} when output was dropped. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    record ProcExit(String run, int code, ExitReason reason, long lastSeq, boolean incomplete, List<Collected> collected)
            implements Message {
        /** Since 1.17 {@code collected}: what the spec's {@code collect} found, read as it ended. */
        public ProcExit {
            collected = collected == null ? List.of() : List.copyOf(collected);
        }

        public ProcExit(String run, int code, ExitReason reason, long lastSeq, boolean incomplete) {
            this(run, code, reason, lastSeq, incomplete, List.of());
        }
    }

    /** End it politely, by force after {@code graceMillis}; the whole process tree. */
    record ProcTerminate(String run, long graceMillis) implements Message {
    }

    /** End it and everything it started, now. */
    /**
     * C → W, 1.14: an employee left company {@code company}: remove their workspaces and CLI session caches on this
     * Worker, {@code user} being their directory there (ending their runs first). Nothing answers it.
     */
    record UserDrop(String company, String user) implements Message {
    }

    record ProcKill(String run) implements Message {
    }

    // --- the model gateway in the Worker (1.16) ---

    /**
     * W → C: the key for one model call a run made to this Worker's gateway with run token {@code token}. {@code failed}
     * and {@code reason}: the key that call just failed on (rate-limited, refused), asking for the next one; absent on
     * the first try. Answered by a {@link GatewayKey} with the same {@code id}.
     */
    record GatewayKeyAsk(String id, String token, String failed, String reason) implements Message {
    }

    /**
     * C → W: the key, for this one call: kept in memory, never written down nor given to the run. {@code key} names it
     * (for asking past it); {@code baseUrl} where the vendor is. {@code error}: {@code revoked} (no such token, ended,
     * or not one sent to this Worker), {@code invalid} (not allowed: the company has no key, an employee's own
     * computer), {@code not_found} (no other key to try).
     */
    record GatewayKey(String id, ErrorBody error, String key, String cli, String protocol, String model, String baseUrl,
                      String apiKey, Boolean bearer) implements Message {
        @Override
        public String toString() { // never print the key
            return "GatewayKey[" + id + " " + (error != null ? error.code() : key) + "]";
        }
    }

    /** W → C: what one finished model call used, as the vendor reported it. Nothing answers it. */
    record GatewayUsed(String token, String model, long input, long output) implements Message {
    }

    // --- WorkspaceFiles ---

    /**
     * One WorkspaceFiles call; answered by a {@link WsResult} with the same {@code id}. Since 1.4, {@code url}: a large
     * file's content goes over HTTP instead of in {@code data} (write, place: the Worker GETs it from there; read: the
     * Worker PUTs it there), with the Worker's own token; the URL works once.
     */
    record WsCall(String id, WsOp op, WsRef ws, String path, String name, String data, String url) implements Message {
    }

    /** The answer to a call: {@code error}, or what that operation returns. */
    record WsResult(String id, ErrorBody error, Entry entry, List<String> names, String data, String path)
            implements Message {
    }

    // --- parts ---

    /**
     * What to run, as {@code LaunchSpec} says it; paths are the Worker's own, or placeholders it makes real
     * ({@code ${run}}, {@code ${cli-config:<cli>}}, {@code ${cli-session:<name>/<session>}}). Since 1.1: {@code company},
     * whose run it is (where its CLI state lives); {@code files}, written before it starts and removed when it ends.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ProcSpec(List<String> argv, String workdir, Map<String, String> env, List<String> keepEnv,
                    List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                    List<String> writable, Output stdout, String stdoutFile, Output stderr, Long timeoutMillis,
                    String company, List<Staged> files, List<Collect> collect) {

        public ProcSpec(List<String> argv, String workdir, Map<String, String> env, List<String> keepEnv,
                        List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                        List<String> writable, Output stdout, String stdoutFile, Output stderr, Long timeoutMillis,
                        String company, List<Staged> files) {
            this(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout, stdoutFile,
                    stderr, timeoutMillis, company, files, null);
        }
    }

    /**
     * Since 1.17. Lines to bring back when it ends, from the CLI's own state on the Worker: under the directory {@code env}
     * names in the run's environment (else {@code home} under the user's home), the files matching {@code glob} that
     * changed while it ran, their lines matching {@code match}, the last {@code tail} of each.
     */
    record Collect(String env, String home, String glob, String match, int tail) {
    }

    /** Since 1.17. What one file gave: its path under that directory, and the lines kept. */
    record Collected(String file, List<String> lines) {
    }

    /** A file for one run: where (starting with a placeholder) and its content. */
    record Staged(String path, String data) {
    }

    record WsRef(String worker, String root) {
    }

    record Entry(boolean directory, long size) {
    }

    /** {@code retryable}: the same request may succeed later or elsewhere (busy, a transient I/O failure). */
    record ErrorBody(ErrorCode code, String message, boolean retryable) {
    }

    enum Stream { stdout, stderr }

    enum Output { pipe, discard, merge }

    /** {@code lost}: the Worker can't tell (it restarted); the outcome is unknown, not a failure. */
    enum ExitReason { exited, killed, timeout, lost }

    enum WsOp { ensure, stat, list, read, write, place, mkdirs, delete, realPath }

    /**
     * {@code invalid}: the request is wrong (a path outside the workspace, through a link) and fails the same anywhere;
     * {@code io}: the Worker's file system or process start failed; {@code duplicate}: that run id was seen before.
     */
    enum ErrorCode { invalid, not_found, io, duplicate, busy, unsupported_version, internal, revoked }
}
