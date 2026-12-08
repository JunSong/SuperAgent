package com.superagent.core.gateway;

import com.superagent.core.process.LaunchSpec;

import java.util.Optional;

/**
 * The control plane's side of the model gateway in the Worker (12-06): a run gets a run token in place of the key and
 * calls its Worker's gateway with it; the Worker asks here for the company's key, one call at a time, and reports what
 * the call used. A token is only good on the Worker its run was sent to.
 */
public interface WorkerGateway {

    /** A run leaving for {@code worker}: the run tokens in it are good there, and nowhere else. */
    void sentTo(String worker, LaunchSpec spec);

    /**
     * The key for one model call {@code worker} took with {@code token}. {@code failed} and {@code reason}: the key that
     * call just failed on, asking for the next; empty when there's no other one. Throws {@link BadToken} for a token
     * that isn't good there, a {@link com.superagent.core.error.ForbiddenException} when the company has no key.
     */
    Optional<Key> key(String worker, String token, String failed, String reason);

    /** What one finished call {@code worker} took with {@code token} used, as the vendor reported it. */
    void used(String worker, String token, String model, long input, long output);

    /** One key for one call: {@code id} names it (to ask past it), {@code baseUrl} the vendor's address. */
    record Key(String id, String cli, String protocol, String model, String baseUrl, String apiKey, boolean bearer) {
        @Override
        public String toString() { // never print the key
            return "Key[" + id + " " + cli + " " + baseUrl + "]";
        }
    }

    /** No such run token, it ended, or it wasn't sent to the Worker asking. */
    final class BadToken extends RuntimeException {
        public BadToken(String message) {
            super(message);
        }
    }
}
