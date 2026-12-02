package com.superagent.core.requirement;

/** Where a requirement came from: it decides whether it needs approval. */
public enum RequirementOrigin {
    /** A person wrote it (board, chat, a to-do they entered themselves). */
    MANUAL,
    /** A to-do picked out of someone's messages. */
    TODO,
    /** An agent proposed it (planning, splitting a bigger one). */
    PROPOSAL,
    /** It lives in an external tool. */
    EXTERNAL
}
