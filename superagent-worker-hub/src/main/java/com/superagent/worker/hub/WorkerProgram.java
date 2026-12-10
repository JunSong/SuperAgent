package com.superagent.worker.hub;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The Worker program this server ships (the one it starts as its embedded Worker), for employees to download onto their
 * own computers (v0.4 §7): the same version as the control plane, so it always speaks its protocol.
 */
@Component
public class WorkerProgram {

    private final String binary;

    public WorkerProgram(@Value("${superagent.worker.binary:}") String binary) {
        this.binary = binary == null ? "" : binary.strip();
    }

    /** The program's file; empty when this server has none (a build run without the release layout). */
    public Optional<Path> file() {
        if (binary.isEmpty()) {
            return Optional.empty();
        }
        Path p = Path.of(binary);
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** The program's file and its sha256 (lowercase hex): what Workers running another one are offered. */
    public record Build(Path file, String sha256, long size) {
    }

    private volatile Build build;
    private volatile java.nio.file.attribute.FileTime builtAt;

    /** As {@link #file}, with its sha256; worked out again only when the file changes (a new release laid down). */
    public Optional<Build> build() {
        Optional<Path> file = file();
        if (file.isEmpty()) {
            return Optional.empty();
        }
        try {
            java.nio.file.attribute.FileTime modified = Files.getLastModifiedTime(file.get());
            Build known = build;
            if (known == null || !modified.equals(builtAt) || !known.file().equals(file.get())) {
                known = new Build(file.get(), sha256(file.get()), Files.size(file.get()));
                build = known;
                builtAt = modified;
            }
            return Optional.of(known);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("cannot read the Worker program " + file.get(), e);
        }
    }

    /** A file's sha256 as lowercase hex. */
    public static String sha256(Path file) throws java.io.IOException {
        java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (java.io.InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                digest.update(buf, 0, n);
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
}
