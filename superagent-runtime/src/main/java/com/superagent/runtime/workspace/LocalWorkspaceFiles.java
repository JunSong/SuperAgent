package com.superagent.runtime.workspace;

import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Workspaces on this machine. Every path is checked the same way before it's touched: inside the workspace, and no
 * symbolic link on the way, so a link an agent left there can't lead the server to a file elsewhere on the host.
 */
public class LocalWorkspaceFiles implements WorkspaceFiles {

    @Override
    public void ensure(WorkspaceRef ws) throws IOException {
        Files.createDirectories(root(ws));
    }

    @Override
    public Optional<Entry> stat(WorkspaceRef ws, String path) throws IOException {
        Path p = resolve(ws, path);
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        boolean dir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        return Optional.of(new Entry(dir, dir ? 0 : Files.size(p)));
    }

    @Override
    public List<String> list(WorkspaceRef ws, String dir) throws IOException {
        Path d = resolve(ws, dir);
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(d)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Override
    public InputStream open(WorkspaceRef ws, String path) throws IOException {
        Path p = resolve(ws, path);
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Not a file in the workspace: " + path);
        }
        return Files.newInputStream(p);
    }

    @Override
    public void write(WorkspaceRef ws, String path, InputStream content) throws IOException {
        Path p = resolve(ws, path);
        Files.createDirectories(p.getParent());
        resolve(ws, root(ws).relativize(p.getParent()).toString()); // the directories just made: still no link
        Files.copy(content, p, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public String place(WorkspaceRef ws, String dir, String name, InputStream content) throws IOException {
        Path d = resolve(ws, dir);
        Files.createDirectories(d);
        String file = Path.of(name).getFileName().toString(); // a name, not a path
        int dot = file.lastIndexOf('.');
        String base = dot > 0 ? file.substring(0, dot) : file;
        String ext = dot > 0 ? file.substring(dot) : "";
        Path target = d.resolve(file);
        for (int i = 2; Files.exists(target, LinkOption.NOFOLLOW_LINKS); i++) {
            target = d.resolve(base + " (" + i + ")" + ext);
        }
        Files.copy(content, target);
        return root(ws).relativize(target).toString().replace('\\', '/');
    }

    @Override
    public void mkdirs(WorkspaceRef ws, String dir) throws IOException {
        Files.createDirectories(resolve(ws, dir));
    }

    @Override
    public void delete(WorkspaceRef ws, String path) throws IOException {
        Path p = resolve(ws, path);
        if (p.equals(root(ws)) || !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path q : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(q);
            }
        }
    }

    private static Path root(WorkspaceRef ws) {
        if (ws == null || !WorkspaceRef.LOCAL.equals(ws.worker())) {
            throw new IllegalArgumentException("Not a workspace on this machine: " + ws);
        }
        return Path.of(ws.root()).toAbsolutePath().normalize();
    }

    /** {@code path} under the workspace, with no symbolic link between the root and it (the root itself may be one). */
    static Path resolve(WorkspaceRef ws, String path) {
        Path root = root(ws);
        Path requested = path == null || path.isBlank() ? root : Path.of(path.strip());
        Path p = (requested.isAbsolute() ? requested : root.resolve(requested)).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("Outside the workspace: " + path);
        }
        Path at = root;
        for (Path part : root.relativize(p)) {
            at = at.resolve(part);
            if (Files.isSymbolicLink(at)) {
                throw new IllegalArgumentException("A link in the workspace: " + root.relativize(at));
            }
        }
        return p;
    }
}
