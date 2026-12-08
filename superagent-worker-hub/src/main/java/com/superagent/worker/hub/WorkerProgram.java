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
}
