package com.superagent.core.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * The files of a workspace, as the control plane may touch them. Paths are relative to the workspace (or absolute
 * within it); one that leaves it, or goes through a symbolic link, is refused with {@link IllegalArgumentException}.
 */
public interface WorkspaceFiles {

    /** What a path is: a directory or a file of {@code size} bytes. */
    record Entry(boolean directory, long size) {
    }

    /** Creates the workspace's root if it isn't there. */
    void ensure(WorkspaceRef ws) throws IOException;

    Optional<Entry> stat(WorkspaceRef ws, String path) throws IOException;

    /** Names in a directory, sorted; empty when there's none. */
    List<String> list(WorkspaceRef ws, String dir) throws IOException;

    /** A file's content; the caller closes it. */
    InputStream open(WorkspaceRef ws, String path) throws IOException;

    /** Writes a file, creating its directories, replacing one that was there. */
    void write(WorkspaceRef ws, String path, InputStream content) throws IOException;

    /** Writes {@code name} into {@code dir} under a name not yet taken there ("a (2).pdf"); returns its relative path. */
    String place(WorkspaceRef ws, String dir, String name, InputStream content) throws IOException;

    void mkdirs(WorkspaceRef ws, String dir) throws IOException;

    /**
     * Where {@code path} really is, links followed: its absolute real path, which must still be under the workspace;
     * empty when nothing is there.
     */
    Optional<String> realPath(WorkspaceRef ws, String path) throws IOException;

    /** Removes a file or a directory with everything in it; nothing when it isn't there. */
    void delete(WorkspaceRef ws, String path) throws IOException;

    default byte[] read(WorkspaceRef ws, String path) throws IOException {
        try (InputStream in = open(ws, path)) {
            return in.readAllBytes();
        }
    }

    default void write(WorkspaceRef ws, String path, byte[] content) throws IOException {
        write(ws, path, new java.io.ByteArrayInputStream(content));
    }
}
