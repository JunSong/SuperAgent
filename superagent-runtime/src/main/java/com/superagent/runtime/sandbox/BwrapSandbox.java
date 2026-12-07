package com.superagent.runtime.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The run's view made with bubblewrap: a fresh mount namespace with only its mounts, its own pid namespace, killed with
 * its parent. The network stays shared (the Worker's own services are on loopback): the run is pointed at the egress
 * proxy, but nothing stops a program that ignores it from going around.
 */
final class BwrapSandbox implements Sandbox {

    private final String bwrap;
    private volatile Egress egress;

    BwrapSandbox(String bwrap) {
        this.bwrap = bwrap;
    }

    @Override
    public String isolation() {
        return "bwrap";
    }

    @Override
    public void egress(Egress egress) {
        this.egress = egress;
    }

    @Override
    public Runnable confine(ProcessBuilder pb, Path workdir, List<String> writable) {
        Egress e = egress;
        if (e != null) {
            Sandbox.proxyEnv(pb.environment(), e);
        }
        pb.command(command(pb.command(), pb.environment(), workdir, writable));
        return () -> { };
    }

    List<String> command(List<String> cmd, Map<String, String> env, Path workdir, List<String> writable) {
        RunView view = RunView.of(cmd, env, workdir, writable);
        List<String> args = new ArrayList<>(List.of(bwrap, "--die-with-parent", "--new-session",
                "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try",
                "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp", "--setenv", "TMPDIR", "/tmp"));
        for (RunView.Mount m : view.mounts) {
            args.addAll(List.of(m.writable() ? "--bind" : "--ro-bind-try", m.source().toString(), m.target().toString()));
        }
        args.addAll(List.of("--chdir", view.workdir.toString(), "--"));
        args.addAll(cmd);
        return args;
    }

    /** Whether bubblewrap can actually make a sandbox here (installed, and user namespaces allowed). */
    static boolean works(String bwrap) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            return false;
        }
        try {
            Process p = new ProcessBuilder(bwrap, "--ro-bind", "/", "/", "--unshare-pid", "true")
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
