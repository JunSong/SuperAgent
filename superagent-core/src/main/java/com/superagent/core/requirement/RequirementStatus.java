package com.superagent.core.requirement;

/** What a person needs to know about a requirement: not started, being done, done (and checked), or set aside. */
public enum RequirementStatus {
    TODO, DOING, DONE, PARKED;

    /** Whether a requirement may go from this state to {@code next}. */
    public boolean canMoveTo(RequirementStatus next) {
        if (next == this) {
            return false;
        }
        return switch (this) {
            case TODO -> next == DOING || next == PARKED;
            case DOING -> next == DONE || next == PARKED;
            case DONE -> next == DOING || next == PARKED; // reopened: done again only after another check
            case PARKED -> next == TODO;
        };
    }
}
