package com.superagent.plugin.writing;

import java.util.List;

/** What the writing checks read: the brief, the planned sections, the evidence log, and what they report. */
public final class Writing {

    private Writing() {
    }

    public record Brief(String genre, String audience, String knows, String purpose, String thesis, int words,
                        String style, String mustUse, String exclude, String acceptance) {
    }

    public record Section(String title, String point, List<String> sources, int words) {
    }

    /** One platform check: {@code level} pass | warn | fail. */
    public record Issue(String check, String level, String where, String note) {
        public boolean failed() {
            return "fail".equals(level);
        }
    }

}
