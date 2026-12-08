package com.superagent.core.process;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Which runs still going on a Worker after the control plane restarted are wanted back: one that is, is held there
 * for its owner to take back by launching under its key ({@link LaunchSpec#key}); any other is ended. Asked in the
 * run's company.
 */
public interface RunAdoption {

    /** Whether the run under {@code key} belongs to a turn that will be picked up again here. */
    boolean wanted(String key);

    /**
     * How a run's tokens are kept for it to be taken back: never the token itself, so that what is stored can't be
     * used; the token the still-running CLI presents is matched against it.
     */
    static String hash(String token) {
        if (token == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
