package com.superagent.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;

/**
 * What the Worker connects with: the platform's registration token until it's registered, then the credential it was
 * given, kept in a file only its user can read so it's used again after a restart.
 */
public final class WorkerCredential {

    private final Path file;
    private volatile String current;

    private WorkerCredential(Path file, String current) {
        this.file = file;
        this.current = current;
    }

    /**
     * The credential kept in {@code file} if there is one, else {@code registrationToken} (null: none given). Neither
     * is an error: a Worker can't connect without one.
     */
    public static WorkerCredential load(Path file, String registrationToken) throws IOException {
        Optional<String> kept = Files.isRegularFile(file) ? Optional.of(Files.readString(file).strip()).filter(s -> !s.isEmpty())
                : Optional.empty();
        String use = kept.orElse(registrationToken == null || registrationToken.isBlank() ? null : registrationToken.strip());
        if (use == null) {
            throw new IllegalArgumentException("not registered yet: set SUPERAGENT_WORKER_TOKEN to the platform's registration "
                    + "token (an admin makes it on the Workers page)");
        }
        return new WorkerCredential(file, use);
    }

    /** Held in memory only (tests). */
    public static WorkerCredential of(String token) {
        return new WorkerCredential(null, token);
    }

    public String current() {
        return current;
    }

    /** The credential it was given on registering: used from now on, and kept (written whole, then moved in place). */
    void replace(String credential) throws IOException {
        if (file != null) {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), ".credential", ".tmp");
            if (tmp.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            }
            Files.writeString(tmp, credential);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        current = credential;
    }
}
