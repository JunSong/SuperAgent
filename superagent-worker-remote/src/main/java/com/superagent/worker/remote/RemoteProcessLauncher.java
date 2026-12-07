package com.superagent.worker.remote;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.ProcessLauncher;
import com.superagent.core.tenant.TenantContext;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;

import java.io.IOException;
import java.util.Locale;

/**
 * Processes started on a Worker, as the company the caller runs in unless the spec names one. An IOException from {@link #launch} means it was not started, nor will be: the Worker
 * refused it, or didn't answer in time (a late start is killed on arrival).
 */
public final class RemoteProcessLauncher implements ProcessLauncher {

    private final WorkerLink link;

    public RemoteProcessLauncher(WorkerLink link) {
        this.link = link;
    }

    @Override
    public LaunchedProcess launch(LaunchSpec spec) throws IOException {
        if (spec.key() != null) {
            RemoteProcess taken = link.adopt(spec.key());
            if (taken != null) {
                return taken; // the same turn's process, still running since before a restart
            }
        }
        String run = spec.key() != null ? spec.key() : WorkerLink.newId();
        RemoteProcess p = new RemoteProcess(run, link);
        Message answer = link.start(p, new Message.ProcStart(run, specOf(spec)));
        if (answer instanceof Message.ProcRejected r) {
            throw new IOException("Worker " + link.worker() + " didn't start it: " + r.error().message());
        }
        p.accepted(((Message.ProcAccepted) answer).pid());
        return p;
    }

    /** A held run under {@code key} won't be taken back: it's ended. */
    @Override
    public void discard(String worker, String key) {
        link.discard(key);
    }

    @Override
    public boolean holds(String worker, String key) {
        return link.holds(key);
    }

    @Override
    public void release(String worker, String key) {
        link.release(key);
    }

    static Message.ProcSpec specOf(LaunchSpec s) {
        return new Message.ProcSpec(s.argv(), s.workdir() == null ? null : s.workdir().toString(), s.env(),
                s.keepEnv(), s.unsetEnv(), s.inheritEnv(), s.findCli(), s.confined(), s.writable(), output(s.stdout()),
                s.stdoutFile(), output(s.stderr()), s.timeout() == null ? null : s.timeout().toMillis(),
                s.company() != null ? s.company() : TenantContext.current().orElse(null),
                s.files().isEmpty() ? null : s.files().stream().map(f -> new Message.Staged(f.path(), Wire.bytes(f.content()))).toList(),
                s.collect().isEmpty() ? null : s.collect().stream()
                        .map(c -> new Message.Collect(c.env(), c.home(), c.glob(), c.match(), c.tail())).toList());
    }

    private static Message.Output output(LaunchSpec.Output o) {
        return Message.Output.valueOf(o.name().toLowerCase(Locale.ROOT));
    }
}
