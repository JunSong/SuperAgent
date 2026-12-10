package com.superagent.worker.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Base64;

/** Messages to and from their JSON text, and the protocol's version. */
public final class Wire {

    /**
     * A different major version can't talk to this one; a higher minor only adds optional fields or meanings. 1.5: a
     * run's {@code workdir} may be {@code ${run}} (its own scratch directory), as the model checks use. 1.6: a Worker
     * registers once with the platform's registration token and is given its id and its own credential
     * ({@code registered}), which it connects with from then on. 1.7: its register info says its capacity, isolation,
     * CLI versions, other programs and {@link Capabilities}. 1.8: {@code resume} follows every {@code registered}, and
     * the control plane ends the runs it lists that nothing there waits for. 1.11: {@code refused} with {@code revoked}
     * may come at any time; the Worker ends its runs at once and stops connecting. 1.12: {@code ${files-mcp}} in a
     * run's argv, env values or staged files is the Worker's file MCP for that run ({@link Capabilities#FILES_MCP}).
     * 1.13: for such a run, in what is written to its stdin too (a CLI told its MCP servers over its stdin: ACP).
     * 1.14: {@code user.drop}, when an employee leaves their company. 1.15: {@code heartbeat} says whether an employee's
     * own computer is idle.
     * 1.16: the model gateway is in the Worker: {@code ${model-gateway}} in a run is its address
     * ({@link Capabilities#MODEL_GATEWAY}), and it asks the control plane for each call's key ({@code gateway.key.ask}).
     * 1.19: its register info says its {@code build} (the sha256 of the program it runs), and an {@code update} after
     * {@code registered} offers the program the control plane carries when that differs.
     */
    public static final int MAJOR = 1, MINOR = 19;

    // Fields this version doesn't know are ignored (a newer minor added them); a type it doesn't know decodes to null.
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(DeserializationFeature.FAIL_ON_INVALID_SUBTYPE, false)
            .configure(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
            .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);

    private Wire() {
    }

    public static String encode(Message m) {
        try {
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not encode " + m.getClass().getSimpleName(), e);
        }
    }

    /** The message, or null for a kind this version doesn't know (to be ignored, not answered). */
    public static Message decode(String text) {
        try {
            return JSON.readValue(text, Message.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a protocol message: " + e.getOriginalMessage(), e);
        }
    }

    public static String bytes(byte[] b) {
        return b == null ? null : Base64.getEncoder().encodeToString(b);
    }

    public static byte[] bytes(String s) {
        return s == null ? new byte[0] : Base64.getDecoder().decode(s);
    }
}
