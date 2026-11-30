package com.superagent.task.harness.worktype;

import com.superagent.task.harness.HarnessState;
import com.superagent.worktypes.WorkTypes;

/** A work type run's starting state from its text, for tests outside this package. */
public final class WorkTypeTestStates {

    private WorkTypeTestStates() {
    }

    public static HarnessState of(String text, String name) {
        return WorkTypeHarness.state(WorkTypes.parse(null, name, null, "company", false, true, true, text));
    }
}
