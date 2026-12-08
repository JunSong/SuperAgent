package com.superagent.worker.hub;

import com.superagent.worker.remote.Transfers;
import org.springframework.stereotype.Component;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The one-time HTTP slots large files go through ({@link Transfers}): each for one Worker, taken once,
 * gone after {@link #TTL}. What a Worker sends lands in a temp file only the server's user reads, removed once read.
 */
@Component
public class HttpTransfers implements Transfers, AutoCloseable {

    /** Where a Worker fetches or sends a slot's file: {@code <PATH>/<token>}. */
    public static final String PATH = "/api/v1/workers/transfer/";
    static final Duration TTL = Duration.ofMinutes(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A slot: what's offered (a GET), or where what's sent goes (a PUT). */
    public record Slot(String worker, InputStream source, CompletableFuture<Path> sink, Instant expires) {
    }

    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "worker-transfers");
        t.setDaemon(true);
        return t;
    });

    public HttpTransfers() {
        sweeper.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    @Override
    public String offer(String worker, InputStream content) {
        return PATH + put(new Slot(worker, content, null, Instant.now().plus(TTL)));
    }

    @Override
    public Incoming expect(String worker) {
        CompletableFuture<Path> arrived = new CompletableFuture<>();
        String url = PATH + put(new Slot(worker, null, arrived, Instant.now().plus(TTL)));
        return new Incoming() {
            @Override
            public String url() {
                return url;
            }

            @Override
            public InputStream await(Duration limit) throws IOException {
                Path file;
                try {
                    file = arrived.get(limit.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    throw new IOException("the Worker didn't send the file within " + limit.toSeconds() + "s");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("interrupted waiting for a Worker's file");
                } catch (ExecutionException e) {
                    throw new IOException("the Worker's file didn't arrive: " + e.getCause().getMessage());
                }
                return new FilterInputStream(Files.newInputStream(file)) {
                    @Override
                    public void close() throws IOException {
                        super.close();
                        Files.deleteIfExists(file);
                    }
                };
            }
        };
    }

    private String put(Slot slot) {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        slots.put(token, slot);
        return token;
    }

    /** The slot, once: only for the Worker it was made for, and only before it expires. */
    public Optional<Slot> take(String token, String worker) {
        Slot s = slots.remove(token);
        if (s == null || !s.worker().equals(worker) || s.expires().isBefore(Instant.now())) {
            if (s != null) {
                end(s, "not this Worker's, or expired");
            }
            return Optional.empty();
        }
        return Optional.of(s);
    }

    /** What a Worker sent for a slot: into a private temp file, handed to whoever waits. */
    public void receive(Slot slot, InputStream body) {
        try {
            Path file = Files.createTempFile("superagent-transfer-", ".bin");
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
            try (body) {
                Files.copy(body, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            slot.sink().complete(file);
        } catch (IOException e) {
            slot.sink().completeExceptionally(e);
        }
    }

    private void sweep() {
        Instant now = Instant.now();
        slots.forEach((token, s) -> {
            if (s.expires().isBefore(now) && slots.remove(token, s)) {
                end(s, "expired");
            }
        });
    }

    private static void end(Slot s, String why) {
        if (s.sink() != null) {
            s.sink().completeExceptionally(new IOException(why));
        }
        if (s.source() != null) {
            try {
                s.source().close();
            } catch (IOException e) {
                // nothing more to do with it
            }
        }
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
        slots.values().forEach(s -> end(s, "closing"));
        slots.clear();
    }
}
