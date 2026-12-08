package com.superagent.runtime.process;


import com.superagent.core.process.StagedFile;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.cli.CliHomes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One run's places on this machine: its placeholders ({@link com.superagent.core.process.Placeholders}) made real
 * paths, its staged files written (private to the server's user: they may hold a key) and removed once it ends.
 * Runs in the run's company, since that decides where its CLI state lives.
 */
final class Staging implements AutoCloseable {

    private static final Pattern PLACE = Pattern.compile(
            "\\$\\{(run|cli-config:([a-z0-9-]+)|cli-session:([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)|cli-home:([a-z0-9-]+))}");

    private final Path workdir;
    private final List<Path> placed = new ArrayList<>();
    private Path runDir;

    Staging(Path workdir) {
        this.workdir = workdir;
    }

    /** {@code text} with every placeholder made a path here; null when a CLI config directory isn't this company's own. */
    String resolve(String text) throws IOException {
        if (text == null || !text.contains("${")) {
            return text;
        }
        Matcher m = PLACE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Path place = place(m);
            if (place == null) {
                return null;
            }
            m.appendReplacement(out, Matcher.quoteReplacement(place.toString()));
        }
        m.appendTail(out);
        if (out.indexOf("${run}") >= 0 || out.indexOf("${cli-") >= 0) {
            throw new IllegalArgumentException("a placeholder this machine doesn't know: " + text);
        }
        return out.toString();
    }

    private Path place(Matcher m) throws IOException {
        if (m.group(1).equals("run")) {
            return runDir();
        }
        if (m.group(2) != null) {
            return CliHomes.companyConfig(m.group(2)); // null: the company runs as the operator, with the machine's own
        }
        if (m.group(5) != null) {
            return CliHomes.companyDir(m.group(5));
        }
        if (workdir == null) {
            throw new IllegalArgumentException("a conversation's CLI state needs its workspace");
        }
        return CliHomes.session(workdir, m.group(4), m.group(3));
    }

    private Path runDir() throws IOException {
        if (runDir == null) {
            Path base = TenantContext.current().isPresent() ? CliHomes.companyDir("tmp") : Path.of(System.getProperty("java.io.tmpdir"));
            runDir = Files.createTempDirectory(base, "run-");
            privateTo(runDir, "rwx------");
        }
        return runDir;
    }

    void write(StagedFile f) throws IOException {
        String path = resolve(f.path());
        if (path == null) {
            throw new IllegalArgumentException("nowhere to put " + f.path() + ": the company uses the machine's own config");
        }
        Path p = Path.of(path);
        Files.createDirectories(p.getParent());
        Files.write(p, f.content());
        privateTo(p, "rw-------");
        placed.add(p);
    }

    private static void privateTo(Path p, String perms) throws IOException {
        if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
        }
    }

    /** Removes what was staged, and the run's own directory. */
    @Override
    public void close() {
        for (Path p : placed) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                // gone with the run's directory below, or left for the CLI state cleanup
            }
        }
        if (runDir != null) {
            try (Stream<Path> all = Files.walk(runDir)) {
                for (Path p : all.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                // a file the process still holds; the company's tmp directory is the place for leftovers
            }
        }
    }
}
