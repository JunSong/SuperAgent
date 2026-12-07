package com.superagent.worker.tck;

import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.remote.WorkerLink;

/** A control plane's link and a Java Worker joined over the protocol: every call a message there and back. */
final class OverTheProtocol implements AutoCloseable {

    final WorkerLink link = new WorkerLink("tck-worker");
    final WorkerSession worker = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
    private final Loopback.Pair pair;

    OverTheProtocol() {
        pair = Loopback.join(link, worker);
        link.attach(pair.a());
        worker.attach(pair.b());
    }

    @Override
    public void close() {
        pair.a().close();
    }
}
