package com.superagent.worker;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.runtime.process.LocalProcessLauncher;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * An employee's Windows computer that connects by itself: {@code --autostart on} keeps a copy of the program in the data
 * directory, has Windows start it at sign-in ({@code HKCU\...\Run}, the user's own: no admin rights) with {@code javaw},
 * which opens no window, and starts it so now; the terminal it was typed in may then be closed. {@code off} takes the
 * sign-in entry away. Its output goes to {@code <data-dir>/worker.log}, and only one runs per data directory.
 */
final class Autostart {

    static final String RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    static final String VALUE = "SuperAgent Worker";
    static final String JAR = "superagent-worker.jar";
    private static final long LOG_LIMIT = 10L * 1024 * 1024;

    private Autostart() {
    }

    static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }

    /** {@code on} or {@code off}, then this process is done: the one started in the background does the work. */
    static void apply(String mode, WorkerMain.Options o) throws IOException, InterruptedException {
        if (!windows()) {
            throw new IllegalArgumentException("开机自动连接目前只在 Windows 上：macOS / Linux 请用 launchd / systemd 启动这一行");
        }
        if ("off".equals(mode)) {
            reg(List.of("reg", "delete", RUN_KEY, "/v", VALUE, "/f"));
            System.out.println("已取消开机自动连接。正在后台运行的那一份，在任务管理器里结束 javaw.exe，或在「我的电脑」页移除这台电脑。");
            return;
        }
        if (!"on".equals(mode)) {
            throw new IllegalArgumentException("--autostart 只能是 on 或 off：" + mode);
        }
        Path jar = o.dataDir().resolve(JAR);
        Path running = Path.of(System.getProperty("java.class.path")).toAbsolutePath().normalize();
        Files.createDirectories(o.dataDir());
        if (!running.equals(jar)) {
            Files.copy(running, jar, StandardCopyOption.REPLACE_EXISTING);
        }
        List<String> command = command(javaw(), jar, o);
        // Imported from a file, not given to reg add: Windows re-splits a command line, and the quotes inside this value
        // (each part is quoted for paths with spaces) would come apart on the way (reg: "invalid syntax").
        Path file = o.dataDir().resolve("autostart.reg");
        Files.write(file, regFile(commandLine(command)).getBytes(StandardCharsets.UTF_16LE));
        try {
            reg(List.of("reg", "import", file.toString()));
        } finally {
            Files.deleteIfExists(file);
        }
        // Now as well, in the background, with the binding code and address given here (a child gets only an allowlist
        // of the environment). Not tracked: it outlives this one, which ends now.
        Path credential = o.dataDir().resolve("credential");
        boolean bound = Files.isRegularFile(credential);
        LaunchedProcess started = launcher().launch(LaunchSpec.of(command, o.dataDir())
                .keepEnv(List.of("SUPERAGENT_WORKER_TOKEN", "SUPERAGENT_CONTROL_URL", "SUPERAGENT_IDLE_MINUTES"))
                .stdout(LaunchSpec.Output.DISCARD).stderr(LaunchSpec.Output.DISCARD).tracked(false));
        Path logFile = o.dataDir().resolve("worker.log");
        if (!connected(started, credential, bound)) {
            boolean stillUp = started.alive();
            if (stillUp) {
                started.kill(); // it would keep retrying in the background, unseen
            }
            throw new IOException("后台的 Worker 没能连上（" + (stillUp ? "20 秒内没有完成注册，已停掉它" : "它已退出")
                    + "）。日志 " + logFile + " 的最后几行：\n" + tail(logFile, 20));
        }
        System.out.println("已在后台运行并连上了，以后开机登录 Windows 时会自动连接；这个窗口可以关掉了。日志：" + logFile);
    }

    /** The last {@code lines} lines of the background one's log: why it didn't connect, without opening the file. */
    static String tail(Path log, int lines) {
        try {
            List<String> all = Files.readAllLines(log, StandardCharsets.UTF_8);
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException | RuntimeException e) {
            return "（读不到日志：" + e.getMessage() + "）";
        }
    }

    /**
     * Whether the one started in the background got going: registered (it keeps its credential) when it had to, else
     * still running a few seconds on. Without this a failed start would look like a success here and just be missing.
     */
    private static boolean connected(LaunchedProcess started, Path credential, boolean bound) throws InterruptedException {
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(bound ? 3 : 20);
        while (System.nanoTime() < until) {
            if (!started.alive()) {
                return false;
            }
            if (!bound && Files.isRegularFile(credential)) {
                return true;
            }
            Thread.sleep(250);
        }
        return bound && started.alive();
    }

    /** What Windows runs at sign-in: the program kept in the data directory, with what this start was given. */
    static List<String> command(Path javaw, Path jar, WorkerMain.Options o) {
        List<String> c = new ArrayList<>(List.of(javaw.toString(), "-jar", jar.toString(), "--server", o.server(),
                "--data-dir", o.dataDir().toString(), "--log-file", o.dataDir().resolve("worker.log").toString()));
        if (o.allowedDirs() != null && !o.allowedDirs().isBlank()) {
            c.addAll(List.of("--allowed-dirs", o.allowedDirs()));
        }
        return c;
    }

    /** One command line as Windows reads it back: every part quoted (paths with spaces), quotes inside dropped. */
    static String commandLine(List<String> command) {
        return String.join(" ", command.stream().map(Autostart::quoted).toList());
    }

    /** One part in quotes; backslashes ending it doubled, or Windows would read the last one with the quote as {@code \"}. */
    private static String quoted(String part) {
        String p = part.replace("\"", "");
        int trailing = p.length() - p.replaceAll("\\\\+$", "").length();
        return "\"" + p + "\\".repeat(trailing) + "\"";
    }

    /** A .reg file setting the sign-in entry to {@code value}: UTF-16 with its mark, as regedit writes them. */
    static String regFile(String value) {
        String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"");
        return "﻿Windows Registry Editor Version 5.00\r\n\r\n[" + RUN_KEY.replace("HKCU", "HKEY_CURRENT_USER")
                + "]\r\n\"" + VALUE + "\"=\"" + escaped + "\"\r\n";
    }

    /** javaw next to the java running now: the same Java, without a console window. */
    private static Path javaw() {
        Path java = Path.of(ProcessHandle.current().info().command().orElse("java"));
        Path w = java.resolveSibling("javaw.exe");
        return Files.isRegularFile(w) ? w : java;
    }

    private static LocalProcessLauncher launcher() {
        return new LocalProcessLauncher(null);
    }

    private static void reg(List<String> argv) throws IOException, InterruptedException {
        LaunchedProcess p = launcher().launch(LaunchSpec.of(argv, Path.of(System.getProperty("java.io.tmpdir")))
                .stderr(LaunchSpec.Output.MERGE).tracked(false));
        // reg writes in the system's own code page (GBK on a Chinese Windows), not Java's default UTF-8.
        String out = new String(p.stdout().readAllBytes(), nativeCharset());
        int exit = p.waitFor();
        // Deleting an entry that isn't there is done already; reg says so in the system's language, so only by its code.
        if (exit != 0 && !(argv.contains("delete") && exit == 1)) {
            throw new IOException("改开机启动项失败（" + String.join(" ", argv.subList(0, 3)) + "）：" + out.strip());
        }
    }

    private static java.nio.charset.Charset nativeCharset() {
        try {
            return java.nio.charset.Charset.forName(System.getProperty("native.encoding"));
        } catch (RuntimeException e) {
            return java.nio.charset.Charset.defaultCharset();
        }
    }

    /** Its output into {@code file} (appended; begun again past 10 MB): started by Windows, it has no window to write to. */
    static void logTo(Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        boolean big = Files.isRegularFile(file) && Files.size(file) > LOG_LIMIT;
        PrintStream out = new PrintStream(Files.newOutputStream(file, StandardOpenOption.CREATE,
                big ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
        System.setOut(out);
        System.setErr(out);
    }

    /**
     * Held while it runs: a second start on the same data directory (a sign-in while one already runs) would take
     * over the first one's connection. Null: one runs already.
     */
    static FileLock single(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        FileChannel ch = FileChannel.open(dataDir.resolve("worker.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = ch.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException inThisProcess) {
            lock = null;
        }
        if (lock == null) {
            ch.close();
        }
        return lock;
    }
}
