package com.superagent.runtime.cli;

import java.nio.file.Path;

/** Lets tests in other packages point {@link CliHomes} at a temp dir. */
public final class CliHomesAccess {

    private CliHomesAccess() {
    }

    public static void setRoot(Path dir) {
        CliHomes.setRoot(dir);
    }
}
