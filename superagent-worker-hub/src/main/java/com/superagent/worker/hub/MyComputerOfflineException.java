package com.superagent.worker.hub;

import com.superagent.core.error.BusyException;

/** v0.4 §7: a run set to go to the employee's own computer, and none of theirs can take it now. */
public class MyComputerOfflineException extends BusyException {

    public static final String CODE = "my_computer_offline";

    public MyComputerOfflineException(String message) {
        super(CODE, message);
    }

    /** Its owner is using it, and it takes work only while idle. */
    public static MyComputerOfflineException inUse() {
        return new MyComputerOfflineException(WorkspacePlacement.IN_USE);
    }
}
