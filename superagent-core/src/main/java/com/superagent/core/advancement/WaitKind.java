package com.superagent.core.advancement;

/**
 * Why a piece of work stopped for a person. It decides what advancement may do about it: answer, go another round on a
 * stronger model, or nothing but tell the person (what only they can fix: an account, a path, a merge conflict).
 */
public enum WaitKind {
    /** The agent asked something it needs to go on. */
    QUESTION,
    /** A plan, spec or outline to agree to before the work starts. */
    CONFIRM_PLAN,
    /** The independent check failed every round it was given. */
    CHECK_EXHAUSTED,
    /** A coding review hit a stop rule (the same issue again, the round or spend limit). */
    REVIEW_STOPPED,
    /** Something only a person can clear: access, a path, the environment, a merge. The default for any stop not named. */
    BLOCKED,
    /** The work failed after its own retries and model upgrades. */
    FAILED;

    /** Answered from the materials, in the person's place. */
    public boolean answerable() {
        return this == QUESTION || this == CONFIRM_PLAN;
    }

    /** Another round, on a stronger model where there is one. */
    public boolean retryable() {
        return this == CHECK_EXHAUSTED || this == REVIEW_STOPPED;
    }

    public static WaitKind parse(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            return BLOCKED;
        }
    }
}
