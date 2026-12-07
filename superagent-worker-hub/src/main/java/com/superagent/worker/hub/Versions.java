package com.superagent.worker.hub;

import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Worker program versions ("0.1.0-RELEASE", "1.2"): compared by their leading numbers; one without any is lowest. */
final class Versions {

    private static final Pattern LEADING = Pattern.compile("^v?(\\d{1,9}(?:\\.\\d{1,9})*)");

    private Versions() {
    }

    static int compare(String a, String b) {
        int[] x = numbers(a), y = numbers(b);
        if (x.length == 0 || y.length == 0) {
            return Boolean.compare(x.length > 0, y.length > 0);
        }
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int c = Integer.compare(i < x.length ? x[i] : 0, i < y.length ? y[i] : 0);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** The dotted numbers it starts with: "0.1.0-RELEASE" → 0, 1, 0; "dev" → none. */
    private static int[] numbers(String v) {
        Matcher m = LEADING.matcher(v == null ? "" : v.strip());
        return m.find() ? Arrays.stream(m.group(1).split("\\.")).mapToInt(Integer::parseInt).toArray() : new int[0];
    }
}
