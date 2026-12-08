package com.superagent.worker.gateway;

import java.io.IOException;
import java.util.Optional;

/** Where a Worker's gateway gets the company's key for each model call, and tells what the call used: the control plane. */
public interface Keys {

    /**
     * The key for one call with run token {@code token}. {@code failed} and {@code reason}: the key it just failed on,
     * asking for the next; empty when there's none. Throws {@link Refused} when the call isn't allowed.
     */
    Optional<Key> key(String token, Key failed, String reason) throws IOException;

    void used(String token, String model, long input, long output);

    /** One key, for one call, in memory only. */
    record Key(String id, String cli, String protocol, String model, String baseUrl, String apiKey, boolean bearer) {
        @Override
        public String toString() { // never print the key
            return "Key[" + id + " " + cli + "]";
        }
    }

    /** Not allowed: {@code status} what the CLI is answered (401 a token that isn't good, 403 otherwise). */
    final class Refused extends RuntimeException {
        private final int status;

        public Refused(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
