package com.superagent.worker.remote;

import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * Workspaces on a Worker. The Worker checks every path (inside the workspace, no link on the way) and answers a
 * refusal as {@code invalid}, thrown here as the IllegalArgumentException the local implementation throws.
 */
public final class RemoteWorkspaceFiles implements WorkspaceFiles {

    /** Up to this a file goes in the message; beyond it, over HTTP (when there's a way to). */
    static final int INLINE = 4 * 1024 * 1024;

    private final WorkerLink link;
    private final Transfers transfers;

    public RemoteWorkspaceFiles(WorkerLink link) {
        this(link, null);
    }

    /** {@code transfers}: how large files go (null: every file in its message). */
    public RemoteWorkspaceFiles(WorkerLink link, Transfers transfers) {
        this.link = link;
        this.transfers = transfers;
    }

    private Message.WsResult call(Message.WsOp op, WorkspaceRef ws, String path, String name, byte[] data) throws IOException {
        return call(op, ws, path, name, data, null);
    }

    private Message.WsResult call(Message.WsOp op, WorkspaceRef ws, String path, String name, byte[] data, String url)
            throws IOException {
        Message.WsResult r = link.call(new Message.WsCall(WorkerLink.newId(), op,
                new Message.WsRef(ws.worker(), ws.root()), path, name, data == null ? null : Wire.bytes(data), url));
        if (r.error() != null) {
            if (r.error().code() == Message.ErrorCode.invalid) {
                throw new IllegalArgumentException(r.error().message());
            }
            throw new IOException(r.error().message());
        }
        return r;
    }

    @Override
    public void ensure(WorkspaceRef ws) throws IOException {
        call(Message.WsOp.ensure, ws, null, null, null);
    }

    @Override
    public Optional<Entry> stat(WorkspaceRef ws, String path) throws IOException {
        Message.Entry e = call(Message.WsOp.stat, ws, path, null, null).entry();
        return e == null ? Optional.empty() : Optional.of(new Entry(e.directory(), e.size()));
    }

    @Override
    public List<String> list(WorkspaceRef ws, String dir) throws IOException {
        List<String> names = call(Message.WsOp.list, ws, dir, null, null).names();
        return names == null ? List.of() : names;
    }

    /** A large file comes back over HTTP, a small one in the answer. */
    @Override
    public InputStream open(WorkspaceRef ws, String path) throws IOException {
        Optional<Entry> e = transfers == null ? Optional.empty() : stat(ws, path);
        if (e.isPresent() && !e.get().directory() && e.get().size() > INLINE) {
            Transfers.Incoming in = transfers.expect(ws.worker());
            call(Message.WsOp.read, ws, path, null, null, in.url());
            return in.await(WorkerLink.CALL_ANSWER);
        }
        return new ByteArrayInputStream(Wire.bytes(call(Message.WsOp.read, ws, path, null, null).data()));
    }

    @Override
    public byte[] read(WorkspaceRef ws, String path) throws IOException {
        try (InputStream in = open(ws, path)) {
            return in.readAllBytes();
        }
    }

    @Override
    public void write(WorkspaceRef ws, String path, InputStream content) throws IOException {
        byte[] head = content.readNBytes(INLINE + 1);
        if (head.length <= INLINE || transfers == null) {
            call(Message.WsOp.write, ws, path, null, concat(head, content));
            return;
        }
        String url = transfers.offer(ws.worker(), new java.io.SequenceInputStream(new ByteArrayInputStream(head), content));
        call(Message.WsOp.write, ws, path, null, null, url);
    }

    @Override
    public String place(WorkspaceRef ws, String dir, String name, InputStream content) throws IOException {
        byte[] head = content.readNBytes(INLINE + 1);
        if (head.length <= INLINE || transfers == null) {
            return call(Message.WsOp.place, ws, dir, name, concat(head, content)).path();
        }
        String url = transfers.offer(ws.worker(), new java.io.SequenceInputStream(new ByteArrayInputStream(head), content));
        return call(Message.WsOp.place, ws, dir, name, null, url).path();
    }

    private static byte[] concat(byte[] head, InputStream rest) throws IOException {
        byte[] tail = rest.readAllBytes();
        if (tail.length == 0) {
            return head;
        }
        byte[] all = java.util.Arrays.copyOf(head, head.length + tail.length);
        System.arraycopy(tail, 0, all, head.length, tail.length);
        return all;
    }

    @Override
    public void mkdirs(WorkspaceRef ws, String dir) throws IOException {
        call(Message.WsOp.mkdirs, ws, dir, null, null);
    }

    @Override
    public Optional<String> realPath(WorkspaceRef ws, String path) throws IOException {
        return Optional.ofNullable(call(Message.WsOp.realPath, ws, path, null, null).path());
    }

    @Override
    public void delete(WorkspaceRef ws, String path) throws IOException {
        call(Message.WsOp.delete, ws, path, null, null);
    }
}
