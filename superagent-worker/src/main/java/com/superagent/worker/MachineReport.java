package com.superagent.worker;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.runtime.cli.CliPaths;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.sandbox.RunSandbox;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a Worker reports about its machine when it registers: what the control plane places runs by.
 * <ul>
 *   <li>{@code clis}: the CLIs it can start; {@code cliVersions}: each one's version, as its {@code --version} says</li>
 *   <li>{@code models}: for a CLI that can say so, the models the account it's signed in to here may use (on an
 *       employee's own computer: what a review there can switch to)</li>
 *   <li>{@code programs}: other programs runs may need (ffmpeg for subtitles, node/npx for stdio MCP servers)</li>
 *   <li>{@code capacity}: how many runs it takes at once; by default (total memory − 4 GB) ÷ 2 GB, at least 1</li>
 *   <li>{@code isolation}: how runs are kept apart ({@code bwrap} or {@code none})</li>
 *   <li>{@code capabilities}: what may be asked of it beyond the basics, so the control plane never goes by version</li>
 * </ul>
 */
public final class MachineReport {

    /** Every CLI a provider runs with (as the catalog names its program: Qoder CN's is qoderclicn), and git. */
    static final List<String> CLIS = java.util.stream.Stream.concat(
            com.superagent.core.provider.ProviderCatalog.all().stream().map(com.superagent.core.provider.ProviderCatalog.Entry::cli),
            java.util.stream.Stream.of("git")).distinct().toList();
    static final List<String> PROGRAMS = List.of("ffmpeg", "node", "npx");
    static final List<String> CAPABILITIES = List.of(com.superagent.worker.protocol.Capabilities.RUN_SCRATCH,
            com.superagent.worker.protocol.Capabilities.FILES_MCP, com.superagent.worker.protocol.Capabilities.MODEL_GATEWAY);

    private static final long GB = 1024L * 1024 * 1024;
    private static final Pattern VERSION = Pattern.compile("\\d+(?:\\.\\d+)+");

    private MachineReport() {
    }

    static Map<String, Object> of(WorkerMain.Options o, CliPaths cliPaths) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("version", version());
        info.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        Map<String, Path> clis = found(CLIS, cliPaths);
        info.put("clis", List.copyOf(clis.keySet()));
        info.put("cliVersions", versions(clis));
        info.put("models", models(clis));
        info.put("programs", List.copyOf(found(PROGRAMS, cliPaths).keySet()));
        info.put("workspaces", o.dataDir().resolve("workspaces").toString());
        info.put("capacity", o.capacity() > 0 ? o.capacity() : capacity(totalMemory()));
        info.put("isolation", RunSandbox.current().isolation());
        info.put("capabilities", CAPABILITIES);
        return info;
    }

    /** This program's version, from its jar ("dev" when it runs from classes, as in tests). */
    static String version() {
        String v = MachineReport.class.getPackage().getImplementationVersion();
        return v == null || v.isBlank() ? "dev" : v;
    }

    /** Runs it takes at once on a machine with {@code memory} bytes: 2 GB each, 4 GB kept for the machine itself. */
    static int capacity(long memory) {
        return (int) Math.max(1, (memory - 4 * GB) / (2 * GB));
    }

    /** A heartbeat: its processes, and this machine's load as far as it can tell (the disk where workspaces go). */
    static com.superagent.worker.protocol.Message.Heartbeat heartbeat(int running, Object workspaces) {
        return heartbeat(running, workspaces, null);
    }

    static com.superagent.worker.protocol.Message.Heartbeat heartbeat(int running, Object workspaces, Boolean idle) {
        Double cpu = null;
        Long memoryFree = null, memoryTotal = null, diskFree = null, diskTotal = null;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            double load = os.getCpuLoad(); // negative when not known yet
            cpu = load >= 0 ? Math.min(1.0, load) : null;
            memoryFree = os.getFreeMemorySize();
            memoryTotal = os.getTotalMemorySize();
        }
        if (workspaces instanceof String dir && !dir.isBlank()) {
            java.io.File at = nearestExisting(new java.io.File(dir));
            if (at != null) {
                diskFree = at.getUsableSpace();
                diskTotal = at.getTotalSpace();
            }
        }
        return new com.superagent.worker.protocol.Message.Heartbeat(running, cpu, memoryFree, memoryTotal, diskFree, diskTotal, idle);
    }

    /** The directory itself, or (not made yet) the closest one above it that exists. */
    private static java.io.File nearestExisting(java.io.File dir) {
        java.io.File d = dir.getAbsoluteFile();
        while (d != null && !d.exists()) {
            d = d.getParentFile();
        }
        return d;
    }

    private static long totalMemory() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os
                ? os.getTotalMemorySize() : 0;
    }

    private static Map<String, Path> found(List<String> names, CliPaths cliPaths) {
        Map<String, Path> found = new LinkedHashMap<>();
        names.forEach(n -> cliPaths.find(n).ifPresent(p -> found.put(n, p)));
        return found;
    }

    /** Asked all at once, a few seconds each at most: one that hangs or says nothing is reported without a version. */
    private static Map<String, String> versions(Map<String, Path> clis) {
        Map<String, CompletableFuture<Optional<String>>> asked = new LinkedHashMap<>();
        clis.forEach((name, path) -> asked.put(name, CompletableFuture.supplyAsync(() -> version(path))));
        Map<String, String> versions = new LinkedHashMap<>();
        asked.forEach((name, f) -> {
            try {
                f.get(15, TimeUnit.SECONDS).ifPresent(v -> versions.put(name, v));
            } catch (Exception e) {
                // no version known for it
            }
        });
        return versions;
    }

    /** The CLIs that list their account's models, and how they're asked. */
    private static final Map<String, List<String>> LIST_MODELS = Map.of("qoderclicn", List.of("--list-models"));

    /** Each listing CLI's models, as it lists them for the account it's signed in to here; none when it can't say. */
    private static Map<String, List<String>> models(Map<String, Path> clis) {
        Map<String, List<String>> models = new LinkedHashMap<>();
        clis.forEach((name, path) -> {
            List<String> ask = LIST_MODELS.get(name);
            if (ask != null) {
                List<String> argv = new java.util.ArrayList<>(List.of(path.toString()));
                argv.addAll(ask);
                List<String> listed = modelsIn(output(argv, LIST_TIMEOUT)); // signs in and asks a server: slower
                if (!listed.isEmpty()) {
                    models.put(name, listed);
                }
            }
        });
        return models;
    }

    /** A model list as such a CLI prints it: a "MODEL" heading, then one name a line; nothing for anything else. */
    static List<String> modelsIn(String out) {
        List<String> lines = out.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        if (lines.isEmpty() || !lines.get(0).equalsIgnoreCase("MODEL")) {
            return List.of(); // not signed in, or an error: no list
        }
        return lines.subList(1, lines.size()).stream().filter(l -> l.matches("[A-Za-z0-9][A-Za-z0-9._:/ -]{0,63}"))
                .distinct().toList();
    }

    static Optional<String> version(Path program) {
        return versionIn(output(List.of(program.toString(), "--version"), VERSION_TIMEOUT));
    }

    private static final java.time.Duration VERSION_TIMEOUT = java.time.Duration.ofSeconds(10);
    /** A just-installed Qoder on Windows took 7 s for its list (a virus scan, its sign-in): 10 s left it empty. */
    private static final java.time.Duration LIST_TIMEOUT = java.time.Duration.ofSeconds(30);

    /**
     * What a short command prints (its first 64 KB); "" when it isn't there, fails or takes longer than {@code limit}.
     * Through the launcher, as every process is: not tracked, its own directory, stderr in with stdout.
     */
    static String output(List<String> argv, java.time.Duration limit) {
        try {
            LaunchedProcess p = new LocalProcessLauncher(null).launch(LaunchSpec.of(
                            argv, Path.of(System.getProperty("java.io.tmpdir")))
                    .stderr(LaunchSpec.Output.MERGE).tracked(false));
            CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> {
                try {
                    return p.stdout().readNBytes(65536);
                } catch (IOException e) {
                    return new byte[0];
                }
            });
            if (!p.waitFor(limit)) {
                p.kill();
                return "";
            }
            return new String(out.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
        } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    static Optional<String> versionIn(String out) {
        Matcher m = VERSION.matcher(out);
        return m.find() ? Optional.of(m.group()) : Optional.empty();
    }
}
