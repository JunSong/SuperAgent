package com.superagent.runtime.workspace;


import com.superagent.core.tenant.TenantContext;
import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.cli.CliHomes;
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
 * The whole machine ({@link WorkspaceRef#machine()}) can be looked at and read by absolute path, never written; so can a
 * company's CLI state directory ({@link WorkspaceRef#cliConfig}, {@link WorkspaceRef#cliSession}), inside it as in a workspace.
 */
public class LocalWorkspaceFiles implements WorkspaceFiles {

    @Override
    public void ensure(WorkspaceRef ws) throws IOException {
        Files.createDirectories(writable(ws));
    }

    @Override
    public Optional<Entry> stat(WorkspaceRef ws, String path) throws IOException {
        Path p = resolve(ws, path);
        LinkOption[] how = ws.isMachine() ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS};
        if (!Files.exists(p, how)) {
            return Optional.empty();
        }
        boolean dir = Files.isDirectory(p, how);
        return Optional.of(new Entry(dir, dir ? 0 : Files.size(p)));
    }

    @Override
    public List<String> list(WorkspaceRef ws, String dir) throws IOException {
        Path d = resolve(ws, dir);
        if (!Files.isDirectory(d, ws.isMachine() ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS})) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(d)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Override
    public InputStream open(WorkspaceRef ws, String path) throws IOException {
        Path p = resolve(ws, path);
        if (!Files.isRegularFile(p, ws.isMachine() ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS})) {
            throw new IllegalArgumentException("Not a file in the workspace: " + path);
        }
        return Files.newInputStream(p);
    }

    @Override
    public void write(WorkspaceRef ws, String path, InputStream content) throws IOException {
        writable(ws);
        Path p = resolve(ws, path);
        Files.createDirectories(p.getParent());
        resolve(ws, root(ws).relativize(p.getParent()).toString()); // the directories just made: still no link
        Files.copy(content, p, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public String place(WorkspaceRef ws, String dir, String name, InputStream content) throws IOException {
        writable(ws);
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
        writable(ws); // a workspace's own: the machine as a whole and a CLI's config are only looked at
        Files.createDirectories(resolve(ws, dir));
    }

    @Override
    public void delete(WorkspaceRef ws, String path) throws IOException {
        writable(ws);
        Path p = lexical(ws, path);
        if (!p.equals(root(ws)) && Files.isSymbolicLink(p)) {
            resolve(ws, root(ws).relativize(p.getParent()).toString()); // the way there: no link
            Files.delete(p); // the link itself, never what it points to
            return;
        }
        p = resolve(ws, path);
        if (p.equals(root(ws)) || !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path q : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(q);
            }
        }
    }

    @Override
    public Optional<String> realPath(WorkspaceRef ws, String path) throws IOException {
        Path p = ws != null && ws.isMachine() ? machinePath(path) : lexical(ws, path);
        if (!Files.exists(p)) {
            return Optional.empty();
        }
        Path real = p.toRealPath();
        if (!ws.isMachine() && !real.startsWith(root(ws).toRealPath())) {
            throw new IllegalArgumentException("Outside the workspace: " + path);
        }
        return Optional.of(real.toString());
    }

    private static Path machinePath(String path) {
        Path p = Path.of(path == null ? "" : path.strip());
        if (!p.isAbsolute()) {
            throw new IllegalArgumentException("A path on the machine must be absolute: " + path);
        }
        return p.normalize();
    }

    private static Path root(WorkspaceRef ws) {
        if (ws == null || !WorkspaceRef.LOCAL.equals(ws.worker()) || ws.isMachine()) {
            throw new IllegalArgumentException("Not a workspace on this machine: " + ws);
        }
        if (ws.isCliState()) {
            String[] parts = ws.cliStateParts();
            if (parts[1].equals("home")) {
                return TenantContext.call(parts[0], () -> CliHomes.companyDir(parts[2]));
            }
            if (parts[1].equals("session")) {
                String[] named = parts[2].split("/", 2);
                return TenantContext.call(parts[0], () -> CliHomes.sessionDir(named[0], named[1]));
            }
            Path own = TenantContext.call(parts[0], () -> CliHomes.companyConfig(parts[2]));
            return own != null ? own : CliHomes.operatorConfig(parts[2]);
        }
        return Path.of(ws.root()).toAbsolutePath().normalize();
    }

    /** The root of a workspace that may be written: not the machine as a whole, not a CLI's config. */
    private static Path writable(WorkspaceRef ws) {
        if (ws != null && ws.isCliState()) {
            throw new IllegalArgumentException("A CLI's state directory is only read: " + ws.root());
        }
        return root(ws);
    }

    /** {@code path} under the workspace (lexically), links not yet looked at. */
    private static Path lexical(WorkspaceRef ws, String path) {
        Path root = root(ws);
        Path requested = path == null || path.isBlank() ? root : Path.of(path.strip());
        Path p = (requested.isAbsolute() ? requested : root.resolve(requested)).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("Outside the workspace: " + path);
        }
        return p;
    }

    /**
     * {@code path} under the workspace, with no symbolic link between the root and it (the root itself may be one).
     * On the whole machine: any absolute path, as the operating system resolves it.
     */
    static Path resolve(WorkspaceRef ws, String path) {
        if (ws != null && ws.isMachine()) {
            return machinePath(path);
        }
        Path root = root(ws);
        Path p = lexical(ws, path);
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
