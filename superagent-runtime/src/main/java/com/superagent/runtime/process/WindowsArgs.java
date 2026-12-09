package com.superagent.runtime.process;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Arguments for a Windows program, quoted so it reads them back as they were. Java puts quotes around an argument with
 * a space but leaves the double quotes inside it as they are, so the program's parser flips in and out of quoting at
 * each one and splits the text between them at its spaces: a prompt with {@code "two words"} in it arrives in pieces
 * (the CLI then reads one piece as the whole prompt). Quoted here by the C runtime's rules instead; Java passes an
 * argument that is already in quotes through unchanged.
 */
final class WindowsArgs {

    private WindowsArgs() {
    }

    /** {@code argv} with every argument after the program quoted; as it is for a batch file, which cmd.exe parses. */
    static List<String> quote(List<String> argv) {
        if (argv.isEmpty() || batch(argv.get(0))) {
            return argv;
        }
        List<String> out = new ArrayList<>(argv.size());
        out.add(argv.get(0));
        for (int i = 1; i < argv.size(); i++) {
            out.add(quote(argv.get(i)));
        }
        return out;
    }

    /**
     * One argument: as it is without a double quote (Java's own quoting is right then, a trailing backslash included);
     * with one, in quotes, each quote escaped and the backslashes before it doubled. (One that also ends in a backslash
     * ends in {@code \\"}, which Java takes for unquoted and quotes again: not seen in a prompt.)
     */
    static String quote(String arg) {
        if (arg.indexOf('"') < 0) {
            return arg;
        }
        StringBuilder b = new StringBuilder(arg.length() + 8).append('"');
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                b.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                b.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        return b.append("\\".repeat(backslashes * 2)).append('"').toString();
    }

    private static boolean batch(String program) {
        String p = program.toLowerCase(Locale.ROOT);
        return p.endsWith(".cmd") || p.endsWith(".bat");
    }
}
