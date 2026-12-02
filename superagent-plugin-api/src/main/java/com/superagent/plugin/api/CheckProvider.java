package com.superagent.plugin.api;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks a plugin brings for a written deliverable, which any work type's writing step can name ({@code checks:
 * [links, numbers]}): the platform runs them itself, so they judge from what is there, not from what the author says.
 */
public interface CheckProvider {

    /** Each check's name (as a work type writes it) → what it checks, in one line. */
    Map<String, String> checks();

    /** Runs the named ones of its checks ({@code names}: a subset of {@link #checks()}) on the document. */
    List<HarnessState.PlatformCheck> run(Set<String> names, CheckInput in);
}
