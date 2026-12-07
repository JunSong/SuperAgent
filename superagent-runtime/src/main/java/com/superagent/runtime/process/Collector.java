package com.superagent.runtime.process;

import com.superagent.core.process.Collect;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Reads what a {@link Collect} asks for, on the machine that ran the process, once it has ended. */
final class Collector {

    private static final int MAX_DEPTH = 8;

    private Collector() {
    }

    /** The root {@code c} reads under, given the run's environment: its variable, else that directory in the user's home. */
    static Path root(Collect c, Map<String, String> env) {
        String named = env.get(c.env());
        return named != null && !named.isBlank() ? Path.of(named)
                : Path.of(System.getProperty("user.home")).resolve(c.home());
    }

    /** What {@code c} finds under {@code root} in files changed since {@code since}; nothing when it can't be read. */
    static List<Collect.Collected> collect(Collect c, Path root, Instant since) {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        PathMatcher glob = FileSystems.getDefault().getPathMatcher("glob:" + c.glob());
        Pattern match = Pattern.compile(c.match());
        List<Collect.Collected> found = new ArrayList<>();
        try (Stream<Path> all = Files.walk(root, MAX_DEPTH)) { // doesn't follow links
            List<Path> files = all.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> glob.matches(root.relativize(p)))
                    .filter(p -> !changed(p).isBefore(since))
                    .sorted(Comparator.comparing(Collector::changed).reversed())
                    .limit(Collect.MAX_FILES).toList();
            for (Path f : files) {
                found.add(new Collect.Collected(root.relativize(f).toString().replace('\\', '/'), lines(f, match, c.tail())));
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            return found; // what could be read
        }
        return found;
    }

    private static List<String> lines(Path f, Pattern match, int tail) throws IOException {
        ArrayDeque<String> kept = new ArrayDeque<>();
        try (BufferedReader in = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.length() <= Collect.MAX_LINE && match.matcher(line).find()) {
                    kept.addLast(line);
                    if (kept.size() > tail) {
                        kept.removeFirst();
                    }
                }
            }
        } catch (java.nio.charset.MalformedInputException e) {
            // not text: what was read so far
        }
        return List.copyOf(kept);
    }

    private static Instant changed(Path p) {
        try {
            return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }
}
