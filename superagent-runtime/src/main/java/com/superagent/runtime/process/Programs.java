package com.superagent.runtime.process;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

/** Finding programs on the machine that runs them: part of starting a process, so it lives with the launcher. */
public final class Programs {

    private Programs() {
    }

    public static boolean executable(Path program) {
        return Files.isExecutable(program);
    }

    /**
     * Git for Windows' bash, found from git.exe on {@code path} ({@code <root>\cmd\git.exe} or {@code <root>\bin\git.exe},
     * bash at {@code <root>\bin\bash.exe}). Looking for "bash" on the PATH instead would usually find
     * {@code C:\Windows\System32\bash.exe}, which starts WSL, not a shell on this machine's files.
     */
    public static Optional<Path> gitBash(String path) {
        for (String entry : path.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                Path git = Path.of(entry.strip(), "git.exe");
                Path root = git.getParent().getParent();
                if (root != null && Files.isRegularFile(git)) {
                    Path bash = root.resolve("bin").resolve("bash.exe");
                    if (Files.isRegularFile(bash)) {
                        return Optional.of(bash);
                    }
                }
            } catch (InvalidPathException e) {
                // a malformed PATH entry: skip it
            }
        }
        return Optional.empty();
    }
}
