package com.superagent.platform.environment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.environment.EnvironmentSoftwareDto;
import com.superagent.api.environment.SoftwareStatusDto;
import com.superagent.api.environment.SoftwareCatalogDto;
import com.superagent.platform.provider.FfmpegService;
import com.superagent.platform.provider.NodeRuntimeService;
import com.superagent.platform.provider.ProviderProbe;
import com.superagent.runtime.cli.CliPaths;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Read-only inventory of the software used by the selected execution environment. */
@Service
public class EnvironmentSoftwareService {
    private static final Pattern VERSION = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)");
    private final NodeRuntimeService node;
    private final FfmpegService ffmpeg;
    private final CliPaths paths;
    private final String runtime;
    private final ProviderProbe probe;
    private static final List<String> SOFTWARE = List.of("node", "npm", "git", "ffmpeg");

    public EnvironmentSoftwareService(NodeRuntimeService node, FfmpegService ffmpeg, CliPaths paths, ProviderProbe probe,
                                      @Value("${superagent.sandbox.runtime:local}") String runtime) {
        this.node = node;
        this.ffmpeg = ffmpeg;
        this.paths = paths;
        this.probe = probe;
        this.runtime = runtime;
    }

    public SoftwareCatalogDto catalog() {
        return new SoftwareCatalogDto(runtime, "local".equalsIgnoreCase(runtime), SOFTWARE);
    }

    public EnvironmentSoftwareDto inspectOne(String id) {
        if (!SOFTWARE.contains(id)) throw new IllegalArgumentException("Unknown software: " + id);
        if (!catalog().supported()) return new EnvironmentSoftwareDto(runtime, false, List.of());
        Instant now = Instant.now();
        SoftwareStatusDto result = switch (id) {
            case "node" -> {
                var n = node.status();
                yield entry(id, n.path() != null, n.version(), n.path(), latestNode(), now);
            }
            case "ffmpeg" -> {
                var f = ffmpeg.status();
                yield entry(id, f.installed(), f.version(), f.path(), latestPackage("ffmpeg"), now);
            }
            case "npm", "git" -> {
                var binary = paths.find(id);
                String version = binary.flatMap(b -> probe.version(b, List.of("--version"))).orElse(null);
                Latest latest = id.equals("npm") ? latestNpm() : latestPackage("git");
                yield entry(id, binary.isPresent(), version, binary.map(java.nio.file.Path::toString).orElse(null), latest, now);
            }
            default -> throw new IllegalStateException();
        };
        return new EnvironmentSoftwareDto(runtime, true, List.of(result));
    }

    public EnvironmentSoftwareDto inspect() {
        if (!"local".equalsIgnoreCase(runtime)) {
            return new EnvironmentSoftwareDto(runtime, false, List.of());
        }
        return new EnvironmentSoftwareDto(runtime, true,
                SOFTWARE.stream().flatMap(id -> inspectOne(id).software().stream()).toList());
    }

    private static SoftwareStatusDto entry(String id, boolean installed, String version, String path, Latest latest, Instant now) {
        Boolean update = newer(latest.version(), version);
        return new SoftwareStatusDto(id, installed, version, path, latest.version(), latest.source(), update, latest.error(), now);
    }

    static Boolean newer(String latest, String current) {
        if (latest == null || current == null || !latest.matches("\\d+\\.\\d+(?:\\.\\d+)?")
                || !current.matches("\\d+\\.\\d+(?:\\.\\d+)?")) return null;
        String[] a = latest.split("\\."), b = current.split("\\.");
        for (int i = 0; i < 3; i++) {
            java.math.BigInteger left = new java.math.BigInteger(i < a.length ? a[i] : "0");
            java.math.BigInteger right = new java.math.BigInteger(i < b.length ? b[i] : "0");
            int comparison = left.compareTo(right);
            if (comparison != 0) return comparison > 0;
        }
        return false;
    }

    private Latest latestNode() {
        try {
            return new Latest(node.latestLts().replaceFirst("^v", ""), "Node.js LTS", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Latest(null, "Node.js LTS", "检查已中断");
        } catch (IOException | RuntimeException e) {
            return new Latest(null, "Node.js LTS", "无法获取 Node.js LTS 版本");
        }
    }

    private Latest latestNpm() {
        return probe.latestNpmVersion("npm").map(v -> new Latest(v, "npm", null))
                .orElseGet(() -> new Latest(null, "npm", "无法获取 npm 版本"));
    }

    private Latest latestPackage(String id) {
        // The package manager's available version is specific to this host, not necessarily the upstream release.
        var brew = paths.find("brew");
        var apt = paths.find("apt-cache");
        List<String> command = brew.isPresent() ? List.of(brew.get().toString(), "info", "--json=v2", id)
                : apt.isPresent() ? List.of(apt.get().toString(), "policy", id) : List.of();
        String source = brew.isPresent() ? "Homebrew" : apt.isPresent() ? "APT" : null;
        if (command.isEmpty()) return new Latest(null, null, "当前系统的软件包版本检查暂不支持");
        try {
            com.superagent.core.process.LaunchedProcess process = com.superagent.runtime.process.Processes.launcher().launch(com.superagent.core.process.LaunchSpec.of(command, null).inheritEnv(true).tracked(false)
                    .stderr(com.superagent.core.process.LaunchSpec.Output.DISCARD).env(java.util.Map.of("HOMEBREW_NO_AUTO_UPDATE", "1", "LC_ALL", "C",
                            "PATH", String.join(java.io.File.pathSeparator, paths.searchPath()))));
            var output = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return new String(process.stdout().readAllBytes(), StandardCharsets.UTF_8); }
                catch (IOException e) { return ""; }
            });
            if (!process.waitFor(java.time.Duration.ofSeconds(10))) {
                process.kill();
                return new Latest(null, source, "版本检查超时");
            }
            if (process.exitCode() != 0) return new Latest(null, source, "无法获取软件包版本");
            String text = output.join();
            String raw = brew.isPresent() ? new ObjectMapper().readTree(text).path("formulae").path(0).path("versions").path("stable").asText("")
                    : text.lines().filter(line -> line.strip().startsWith("Candidate:")).findFirst().orElse("");
            var match = VERSION.matcher(raw);
            return match.find() ? new Latest(match.group(1), source, null) : new Latest(null, source, "未找到可用软件包版本");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Latest(null, source, "检查已中断");
        } catch (IOException | RuntimeException e) {
            return new Latest(null, source, "无法获取软件包版本");
        }
    }

    private record Latest(String version, String source, String error) { }
}
