package com.superagent.runtime.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * The sandbox this Worker runs everything in, chosen with its {@code --sandbox}: {@code auto} (bubblewrap when it
 * works here, else none, with a warning), {@code bwrap} or {@code docker} (required: the Worker won't start without
 * it), {@code off}. Docker is never picked by itself: a container per run, each with its own limits, is a choice.
 */
public final class RunSandbox {

    private static final Logger log = LoggerFactory.getLogger(RunSandbox.class);

    /** Nothing confines the run. */
    public static final Sandbox OFF = new Sandbox() {
        @Override public String isolation() { return NONE; }
        @Override public Runnable confine(ProcessBuilder pb, Path workdir, List<String> writable) { return () -> { }; }
    };

    private static volatile Sandbox current = OFF;

    private RunSandbox() {
    }

    /** The sandbox this Worker started with (off in unit tests, and on the control plane, which runs nothing). */
    public static Sandbox current() {
        return current;
    }

    /** Chooses the sandbox for {@code mode}; under Docker, this Worker's containers are named by {@code dataDir}. */
    public static Sandbox start(String mode, Path dataDir) {
        String m = mode == null ? "auto" : mode.strip().toLowerCase(Locale.ROOT);
        Sandbox chosen = switch (m) {
            case "off", "none", "false" -> OFF;
            case "bwrap" -> {
                if (!BwrapSandbox.works("bwrap")) {
                    throw new IllegalStateException("--sandbox bwrap, but bubblewrap can't run here: install it, "
                            + "or allow unprivileged user namespaces");
                }
                yield new BwrapSandbox("bwrap");
            }
            case "docker" -> DockerSandbox.start(dataDir);
            default -> BwrapSandbox.works("bwrap") ? new BwrapSandbox("bwrap") : OFF;
        };
        if (chosen.active()) {
            log.info("Agent runs are sandboxed with {}: each sees only its workspace and its company's CLI state",
                    chosen.isolation());
        } else if (!"off".equals(m) && !"none".equals(m) && !"false".equals(m)) {
            log.warn("Agent runs are NOT sandboxed (bubblewrap isn't available on this machine): an agent can read any "
                    + "file this Worker's user can. Install bubblewrap, or start with --sandbox docker.");
        }
        current = chosen;
        return chosen;
    }
}
