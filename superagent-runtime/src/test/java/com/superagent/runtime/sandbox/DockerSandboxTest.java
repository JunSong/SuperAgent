package com.superagent.runtime.sandbox;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A run in its own container: the same view as under bubblewrap, secrets by name only, no network but the Worker's own
 * ports it was given, gone when it's killed.
 */
class DockerSandboxTest {

    @Test
    void theRunsViewBecomesVolumesAndItsEnvironmentGoesByNameOnly(@TempDir Path tmp) throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Path data = tmp.resolve("w-1");
        DockerSandbox box = new DockerSandbox("/usr/bin/docker", data, "1000:1000", Map.of());
        Map<String, String> env = Map.of("PATH", "/usr/bin", "ANTHROPIC_API_KEY", "sk-secret", "DOCKER_HOST", "unix:///x",
                "TMPDIR", "/var/tmp");

        List<String> args = box.command("superagent-run-1", List.of("/usr/bin/claude", "-p", "hi"), env, ws,
                List.of(tmp.resolve("gone").toString()), null);

        assertThat(args).containsSequence("/usr/bin/docker", "run", "--rm", "-i", "--init", "--name", "superagent-run-1");
        assertThat(args).containsSequence("--label", DockerSandbox.OWNER + "=" + data).containsSequence("--network", "none").containsSequence("--user", "1000:1000")
                .contains("--cap-drop", "no-new-privileges").containsSequence("-w", ws.toString());
        assertThat(args).containsSequence("-v", ws + ":" + ws).containsSequence("-v", "/usr:/usr:ro");
        assertThat(args).noneMatch(a -> a.contains("sk-secret") || a.contains("gone") || a.startsWith("/nix"));
        assertThat(args).containsSequence("-e", "ANTHROPIC_API_KEY").containsSequence("-e", "PATH")
                .doesNotContain("DOCKER_HOST").containsSequence("-e", "TMPDIR=/tmp");
        assertThat(args.subList(args.indexOf(DockerSandbox.IMAGE), args.size()))
                .containsExactly(DockerSandbox.IMAGE, "/usr/bin/claude", "-p", "hi");
        assertThat(args.stream().filter(a -> a.endsWith(":" + ws))).hasSize(1); // one mount per target

        // With the Worker's services up, the relay starts first: the Worker's sandbox directory and JVM are mounted.
        Files.createDirectories(data.resolve("sandbox"));
        String jdk = System.getProperty("java.home");
        List<String> relayed = box.command("superagent-run-2", List.of("/usr/bin/claude"), env, ws, List.of(),
                new Sandbox.Egress("http://127.0.0.1:7001", java.util.Set.of(7001, 7003, 7002)));
        assertThat(relayed).containsSequence("-v", data.resolve("sandbox") + ":" + DockerSandbox.INSIDE + ":ro")
                .containsSequence("-v", jdk + ":" + jdk + ":ro").containsSequence("--network", "none");
        assertThat(relayed.subList(relayed.indexOf(DockerSandbox.IMAGE) + 1, relayed.size())).startsWith(jdk + "/bin/java")
                .containsSequence(RunRelay.class.getName(), DockerSandbox.INSIDE + "/bridge.sock", "7001,7002,7003", "--",
                        "/usr/bin/claude");
    }

    @Test
    void aRealRunSeesItsWorkspaceWritesAsTheWorkerAndIsGoneWhenKilled(@TempDir Path tmp) throws Exception {
        DockerSandbox box;
        try {
            box = DockerSandbox.start(tmp.resolve("worker-" + UUID.randomUUID().toString().substring(0, 8)));
        } catch (IllegalStateException e) {
            assumeTrue(false, "Docker isn't usable here: " + e.getMessage());
            return;
        }
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Files.writeString(Files.createDirectories(tmp.resolve("other")).resolve("secret.txt"), "not yours");
        // Two of "the Worker's own services" on loopback; the run is given one of them.
        HttpServer given = serving("from-the-worker"), notGiven = serving("not-for-runs");
        int port = given.getAddress().getPort(), other = notGiven.getAddress().getPort();
        box.egress(new Sandbox.Egress("http://127.0.0.1:" + port, java.util.Set.of(port)));
        ProcessBuilder pb = new ProcessBuilder("/usr/bin/bash", "-c",
                "echo made > out.txt; echo \"key=$RUN_KEY proxy=$HTTPS_PROXY\"; ls " + tmp.resolve("other") + " 2>&1 | head -1; "
                        + "curl -s -m 5 http://127.0.0.1:" + port + "/; echo; curl -s -m 5 http://127.0.0.1:" + other
                        + "/ || echo other-unreachable; curl -s -m 5 --noproxy '*' http://1.1.1.1/ || echo no-network; id -u")
                .redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "RUN_KEY", "k-123"));
        box.confine(pb, ws, List.of());
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();

        assertThat(out).contains("key=k-123 proxy=http://127.0.0.1:" + port).contains("No such file")
                .doesNotContain("secret.txt").contains("from-the-worker").contains("other-unreachable")
                .doesNotContain("not-for-runs").contains("no-network");
        given.stop(0);
        notGiven.stop(0);
        assertThat(out.strip().lines().reduce((a, b) -> b).orElseThrow())
                .isEqualTo(String.valueOf(Files.getAttribute(Path.of("/proc/self"), "unix:uid")));
        assertThat(Files.readString(ws.resolve("out.txt")).strip()).isEqualTo("made");
        assertThat(Files.getAttribute(ws.resolve("out.txt"), "unix:uid")).isEqualTo(Files.getAttribute(Path.of("/proc/self"), "unix:uid"));

        // Killing the docker client leaves its container running: the run's stop removes it.
        ProcessBuilder slow = new ProcessBuilder("/usr/bin/sleep", "300");
        slow.environment().clear();
        slow.environment().put("PATH", "/usr/bin:/bin");
        Runnable stop = box.confine(slow, ws, List.of());
        String name = slow.command().get(slow.command().indexOf("--name") + 1);
        Process s = slow.start();
        assertThat(waitFor(() -> running(name), Duration.ofSeconds(30))).as("container up").isTrue();
        s.destroyForcibly();
        stop.run();
        assertThat(waitFor(() -> !running(name), Duration.ofSeconds(30))).as("container gone").isTrue();
    }

    private static HttpServer serving(String text) throws java.io.IOException {
        HttpServer s = HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        s.createContext("/", x -> {
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        return s;
    }

    private static boolean running(String name) {
        try {
            Process p = new ProcessBuilder("docker", "ps", "-q", "--filter", "name=" + name).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(30, TimeUnit.SECONDS);
            return !out.isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean waitFor(java.util.function.BooleanSupplier ok, Duration within) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (System.nanoTime() < end) {
            if (ok.getAsBoolean()) {
                return true;
            }
            Thread.sleep(200);
        }
        return false;
    }
}
