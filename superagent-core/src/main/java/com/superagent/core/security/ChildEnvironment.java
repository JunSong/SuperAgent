package com.superagent.core.security;

import java.util.Locale;
import java.util.Set;

/**
 * What a child process run on a user's behalf (an agent CLI, an MCP server, git in a task's repository) may see of
 * the server's environment. By default a child inherits all of it — the database password, the master key, the
 * operator's own vendor keys — and an agent with a shell need only run {@code env} to read them. So a child starts
 * from this allowlist instead: enough to find programs, locate home and temp, speak the right language, go through
 * the machine's proxy and trust its certificates. The caller then adds what the run itself needs (its key).
 */
public final class ChildEnvironment {

    private static final Set<String> KEEP = Set.of(
            "PATH", "HOME", "USER", "LOGNAME", "SHELL", "TERM", "TMPDIR", "TMP", "TEMP", "TZ", "LANG", "LANGUAGE",
            // Proxies (a server behind one can't reach the model APIs without them) and the certificates to trust.
            "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "ALL_PROXY",
            "NODE_EXTRA_CA_CERTS", "SSL_CERT_FILE", "SSL_CERT_DIR", "REQUESTS_CA_BUNDLE",
            // Where the operator put the CLIs' own config (not secrets in themselves).
            "CODEX_HOME", "CLAUDE_CONFIG_DIR", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_DATA_HOME", "XDG_RUNTIME_DIR",
            // Windows needs these for anything to start.
            "SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT", "APPDATA", "LOCALAPPDATA", "USERPROFILE", "PROGRAMDATA");

    private ChildEnvironment() {
    }

    /** Drops everything outside the allowlist (and {@code alsoKeep}) from {@code pb}'s environment; returns {@code pb}. */
    public static ProcessBuilder limit(ProcessBuilder pb, String... alsoKeep) {
        Set<String> extra = Set.of(alsoKeep);
        pb.environment().keySet().removeIf(name -> !kept(name) && !extra.contains(name));
        return pb;
    }

    static boolean kept(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        return KEEP.contains(n) || n.startsWith("LC_");
    }
}
