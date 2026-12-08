package com.superagent.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Clears the workspaces nothing has changed in for a while. The employees' ({@code <company>/<employee>/chats|tasks/*})
 * after {@code keep}, never less than {@link #EMPLOYEE_MIN} and not sooner when the disk is tight: what an agent left
 * there undelivered is still theirs to come back to for two weeks. The platform's scratch areas
 * ({@code <company>/scratch/*}, one-off runs such as a memory summary) after {@link #SCRATCH_IDLE}, or an hour when the
 * disk is tight. One cleared is made again on the next run there. Never one a run is working in. Workspaces of no one's
 * ({@code <company>/chats|tasks/*}) stay: by default the server's own from before the Workers lie there too, which an
 * upgrade keeps for people to copy from.
 */
final class ScratchSweeper {

    private static final Logger log = LoggerFactory.getLogger(ScratchSweeper.class);
    static final Duration TIGHT_IDLE = Duration.ofHours(1);
    static final Duration SCRATCH_IDLE = Duration.ofHours(24);
    static final Duration EMPLOYEE_MIN = Duration.ofDays(14);
    /** Under this share of the disk free, it's tight. */
    static final double TIGHT_SHARE = 0.10;

    private final Path workspaces;
    private final Duration keep;
    private final BooleanSupplier tight;
    private final Clock clock;
    private final java.util.function.Predicate<Path> inUse;

    /** {@code keep}: how long an employee's workspace is kept unchanged; {@code inUse}: whether a run works there now. */
    ScratchSweeper(Path workspaces, Duration keep, java.util.function.Predicate<Path> inUse) {
        this(workspaces, keep, () -> diskTight(workspaces), Clock.systemUTC(), inUse);
    }

    ScratchSweeper(Path workspaces, Duration keep, BooleanSupplier tight, Clock clock, java.util.function.Predicate<Path> inUse) {
        this.workspaces = workspaces;
        this.keep = keep.compareTo(EMPLOYEE_MIN) < 0 ? EMPLOYEE_MIN : keep;
        this.tight = tight;
        this.clock = clock;
        this.inUse = inUse;
    }

    /** The company-level names that aren't an employee's directory: the platform's scratch, no one's, coding checkouts. */
    static final java.util.Set<String> NOT_EMPLOYEES = java.util.Set.of("scratch", "chats", "tasks", "code");

    /** Removes each scratch directory idle long enough; returns how many. */
    int sweep() {
        if (!Files.isDirectory(workspaces)) {
            return 0;
        }
        boolean tightNow = tight.getAsBoolean();
        Instant scratchBefore = clock.instant().minus(tightNow ? TIGHT_IDLE : SCRATCH_IDLE);
        Instant before = clock.instant().minus(keep);
        int removed = 0;
        try (DirectoryStream<Path> companies = Files.newDirectoryStream(workspaces)) {
            for (Path company : companies) {
                if (!Files.isDirectory(company, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                removed += sweep(company.resolve("scratch"), scratchBefore);
                try (DirectoryStream<Path> people = Files.newDirectoryStream(company)) {
                    for (Path employee : people) {
                        if (NOT_EMPLOYEES.contains(employee.getFileName().toString())
                                || !Files.isDirectory(employee, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        removed += sweep(employee.resolve("chats"), before) + sweep(employee.resolve("tasks"), before);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("workspace sweep in {} stopped: {}", workspaces, e.getMessage()); // tried again next time
        }
        if (removed > 0) {
            log.info("cleared {} idle workspace{}{}", removed, removed == 1 ? "" : "s", tightNow ? " (disk tight)" : "");
        }
        return removed;
    }

    /** The entries of {@code area} unchanged since {@code before} and not in use, removed; how many. */
    private int sweep(Path area, Instant before) throws IOException {
        if (!Files.isDirectory(area, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int removed = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(area)) {
            for (Path entry : entries) {
                if (!inUse.test(entry) && lastChanged(entry).isBefore(before)) {
                    delete(entry);
                    removed++;
                }
            }
        }
        return removed;
    }

    /** The newest change anywhere in it; one that can't be read counts as now, so it's kept. */
    private Instant lastChanged(Path entry) {
        AtomicLong newest = new AtomicLong();
        try (Stream<Path> all = Files.walk(entry)) { // doesn't follow links
            all.forEach(p -> {
                try {
                    newest.accumulateAndGet(Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis(), Math::max);
                } catch (IOException e) {
                    newest.set(Long.MAX_VALUE);
                }
            });
        } catch (IOException | java.io.UncheckedIOException e) {
            return Instant.MAX;
        }
        return newest.get() == Long.MAX_VALUE ? Instant.MAX : Instant.ofEpochMilli(newest.get());
    }

    private static void delete(Path entry) throws IOException {
        Files.walkFileTree(entry, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean diskTight(Path dir) {
        try {
            var store = Files.getFileStore(dir);
            return store.getTotalSpace() > 0 && (double) store.getUsableSpace() / store.getTotalSpace() < TIGHT_SHARE;
        } catch (IOException e) {
            return false;
        }
    }
}
