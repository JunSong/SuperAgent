package com.superagent.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v0.4 §3: scratch and employees' workspaces idle 24 hours are cleared, sooner when the disk is tight; never one a run
 * works in, nor one of no one's (the server's own from before the Workers may lie there).
 */
class ScratchSweeperTest {

    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");

    @TempDir
    Path workspaces;

    private Path made(String path, Duration ago) throws Exception {
        Path file = workspaces.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        FileTime t = FileTime.from(NOW.minus(ago));
        for (Path p = file; !p.equals(workspaces); p = p.getParent()) {
            Files.setLastModifiedTime(p, t);
        }
        return file;
    }

    @Test
    void clearsScratchIdleLongEnoughAndNothingElse() throws Exception {
        Path stale = made("acme/scratch/mem-1/out.txt", Duration.ofHours(30));
        Path recent = made("acme/scratch/mem-2/out.txt", Duration.ofHours(2));
        Path touched = made("acme/scratch/mem-3/deep/out.txt", Duration.ofHours(30));
        Files.setLastModifiedTime(touched, FileTime.from(NOW.minus(Duration.ofMinutes(5)))); // written to just now
        Path idleChat = made("acme/u-1/chats/c1/report.md", Duration.ofDays(15));
        Path idleTask = made("acme/u-1/tasks/t1/notes.md", Duration.ofDays(15));
        Path working = made("acme/u-1/tasks/t2/notes.md", Duration.ofDays(15)); // a resident CLI works there, quietly
        Path lastWeek = made("acme/u-1/chats/c2/report.md", Duration.ofDays(13));
        Path oldOwn = made("acme/chats/s0/report.md", Duration.ofDays(10));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        java.util.function.Predicate<Path> inUse = dir -> dir.equals(working.getParent());

        assertThat(new ScratchSweeper(workspaces, Duration.ofHours(24), () -> false, clock, inUse).sweep())
                .as("asked for a day: an employee's workspace is still kept 14 days").isEqualTo(3);
        assertThat(stale.getParent()).doesNotExist();
        assertThat(idleChat.getParent()).doesNotExist();
        assertThat(idleTask.getParent()).doesNotExist();
        assertThat(recent).exists();
        assertThat(touched).exists();
        assertThat(working).as("a run works there").exists();
        assertThat(oldOwn).as("no one's: maybe the server's own from before the Workers").exists();
        assertThat(lastWeek).as("an employee's, idle under 14 days").exists();

        assertThat(new ScratchSweeper(workspaces, Duration.ofHours(24), () -> true, clock, inUse).sweep())
                .as("disk tight: idle an hour is enough").isEqualTo(1);
        assertThat(recent.getParent()).doesNotExist();
        assertThat(touched).exists();
        assertThat(oldOwn).exists();
        assertThat(lastWeek).as("not sooner for an employee's, disk tight or not").exists();
    }
}
