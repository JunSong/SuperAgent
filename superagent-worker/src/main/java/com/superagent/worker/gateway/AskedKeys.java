package com.superagent.worker.gateway;

import com.superagent.worker.protocol.Message;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** {@link Keys} asked of the control plane over the Worker's connection ({@code gateway.key.ask}, protocol 1.16). */
public final class AskedKeys implements Keys {

    static final Duration ANSWER = Duration.ofSeconds(15);

    private final Consumer<Message> send;
    private final Map<String, CompletableFuture<Message.GatewayKey>> waiting = new ConcurrentHashMap<>();

    /** {@code send}: puts a message on the connection now, or throws (none up). */
    public AskedKeys(Consumer<Message> send) {
        this.send = send;
    }

    @Override
    public Optional<Key> key(String token, Key failed, String reason) throws IOException {
        String id = "g-" + UUID.randomUUID();
        CompletableFuture<Message.GatewayKey> answer = new CompletableFuture<>();
        waiting.put(id, answer);
        try {
            send.accept(new Message.GatewayKeyAsk(id, token, failed == null ? null : failed.id(), reason));
            Message.GatewayKey k = answer.get(ANSWER.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (k.error() != null) {
                return switch (k.error().code()) {
                    case not_found -> Optional.empty();
                    case revoked -> throw new Refused(401, k.error().message());
                    default -> throw new Refused(403, k.error().message());
                };
            }
            return Optional.of(new Key(k.key(), k.cli(), k.protocol(), k.model(), k.baseUrl(), k.apiKey(),
                    Boolean.TRUE.equals(k.bearer())));
        } catch (RuntimeException e) {
            if (e instanceof Refused r) {
                throw r;
            }
            throw new IOException("the control plane can't be asked for the key now: " + e.getMessage(), e);
        } catch (TimeoutException e) {
            throw new IOException("the control plane didn't give the key within " + ANSWER.toSeconds() + "s", e);
        } catch (ExecutionException e) {
            throw new IOException("asking for the key failed: " + e.getCause(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted asking for the key", e);
        } finally {
            waiting.remove(id);
        }
    }

    /** The control plane's answer to one of the asks. */
    public void answered(Message.GatewayKey k) {
        CompletableFuture<Message.GatewayKey> f = waiting.get(k.id());
        if (f != null) {
            f.complete(k);
        }
    }

    @Override
    public void used(String token, String model, long input, long output) {
        send.accept(new Message.GatewayUsed(token, model, input, output));
    }
}
