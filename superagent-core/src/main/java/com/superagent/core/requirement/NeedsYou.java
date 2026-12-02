package com.superagent.core.requirement;

/** Why a requirement waits on a person; the only moments a person has to act. */
public enum NeedsYou {
    /** An agent proposed it: approve or reject. */
    APPROVE,
    /** Its tasks are over and no lead agent checks them: say whether it's done. */
    CONFIRM_DONE,
    /** Its tasks keep failing: say how to go on, or park it. */
    STUCK
}
