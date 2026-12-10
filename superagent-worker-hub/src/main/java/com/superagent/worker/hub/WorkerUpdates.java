package com.superagent.worker.hub;

import com.superagent.worker.protocol.Message;
import com.superagent.worker.remote.Transfers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps Workers on the program this control plane carries ({@link WorkerProgram}): one that registers with another
 * {@code build} is offered this one ({@link Message.Update}), fetched once through a transfer with its own credential.
 * So a new release reaches employees' computers by itself, each when none of its runs is going (the Worker decides).
 */
@Component
public class WorkerUpdates {

    /** In register info: the sha256 of the program the Worker runs; absent when it doesn't run from one (or is older). */
    public static final String BUILD = "build";

    private static final Logger log = LoggerFactory.getLogger(WorkerUpdates.class);

    private final WorkerProgram program;
    private final Transfers transfers;

    @org.springframework.beans.factory.annotation.Autowired
    public WorkerUpdates(WorkerProgram program, HttpTransfers transfers) {
        this(program, (Transfers) transfers);
    }

    WorkerUpdates(WorkerProgram program, Transfers transfers) {
        this.program = program;
        this.transfers = transfers;
    }

    /** What to send a Worker that just registered with {@code info}: an update when it runs another program, else none. */
    public Optional<Message.Update> offerFor(String workerId, Map<String, Object> info) {
        if (!(info.get(BUILD) instanceof String running) || running.isBlank()) {
            return Optional.empty(); // older than self-updating, or not running from a program file: replaced by hand
        }
        Optional<WorkerProgram.Build> carried = program.build();
        if (carried.isEmpty() || carried.get().sha256().equalsIgnoreCase(running.strip())) {
            return Optional.empty();
        }
        WorkerProgram.Build b = carried.get();
        try {
            String path = transfers.offer(workerId, Files.newInputStream(b.file()));
            log.info("Worker {} runs {}: offering {}", workerId, abbreviated(running), abbreviated(b.sha256()));
            return Optional.of(new Message.Update(path, b.sha256(), b.size()));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot offer the Worker program " + b.file(), e);
        }
    }

    private static String abbreviated(String sha) {
        return sha.length() > 12 ? sha.substring(0, 12) : sha;
    }
}
