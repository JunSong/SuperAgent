package com.superagent.plugin.coding;

import java.util.Set;

/**
 * Files that running code leaves behind and no repository means to hold: interpreter caches, tool caches, installed
 * dependencies. A task never commits a new one, whoever ran the code (the verify step, or the agent testing its own
 * work). Only unambiguous names: {@code build/}, {@code dist/} or {@code target/} can be a project's real folders.
 */
final class CacheFiles {

    private static final Set<String> DIRS = Set.of("__pycache__", ".pytest_cache", ".mypy_cache", ".ruff_cache",
            ".hypothesis", ".tox", ".nox", "node_modules", ".gradle", ".next", ".nuxt", ".parcel-cache", ".turbo");
    private static final Set<String> FILES = Set.of(".DS_Store", "Thumbs.db", ".eslintcache");

    private CacheFiles() {
    }

    /** Whether {@code path} (relative, '/'-separated, as git prints it) is such a file or lies in such a folder. */
    static boolean is(String path) {
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (DIRS.contains(parts[i])) {
                return true;
            }
        }
        String name = parts[parts.length - 1];
        return FILES.contains(name) || name.endsWith(".pyc") || name.endsWith(".pyo");
    }
}
