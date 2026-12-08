package com.superagent.runtime.sandbox;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What confines a process run on a user's behalf (an agent CLI, a coding task's build) to its {@link RunView}. A Worker
 * has one, chosen with {@code --sandbox}: bubblewrap, Docker, or none ({@link RunSandbox}).
 */
public interface Sandbox {

    String NONE = "none";

    /** What the Worker reports as its isolation: {@code bwrap}, {@code docker} or {@code none}. */
    String isolation();

    default boolean active() {
        return !NONE.equals(isolation());
    }

    /**
     * Rewrites {@code pb} to run inside, in {@code workdir}, with {@code writable} (the admin's code directories) bound
     * writable too (call it last, after the environment and the resolved command are set). Returns what else to end
     * when the process is killed: killing a Docker client leaves its container running.
     */
    Runnable confine(ProcessBuilder pb, Path workdir, List<String> writable);

    /**
     * What a run reaches besides its files (12-06 §6.3): the Worker's egress proxy, and the Worker's own loopback
     * ports (model gateway, file MCP, the proxy itself).
     */
    record Egress(String proxy, Set<Integer> ports) {
        public Egress {
            ports = Set.copyOf(ports);
        }
    }

    /** Told once, when the Worker's own services are up, before any run. */
    default void egress(Egress egress) {
    }

    /** Points a run's tools at the proxy; loopback (the Worker's own services) stays direct. */
    static void proxyEnv(Map<String, String> env, Egress egress) {
        for (String k : List.of("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")) {
            env.put(k, egress.proxy());
        }
        env.put("NO_PROXY", "127.0.0.1,localhost,::1");
        env.put("no_proxy", "127.0.0.1,localhost,::1");
    }
}
