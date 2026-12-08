package com.superagent.core.file;

/**
 * The content of a file in Files that an employee can see, for a platform tool that works on one: given by its id,
 * never taken from a run's workspace (v0.4 §3).
 */
public interface FileContents {

    /** A file read whole. */
    record Read(String name, String mimeType, byte[] bytes) {
    }

    /** File {@code id}, as {@code user} may see it; refused when it's a link or larger than {@code maxBytes}. */
    Read read(String id, String user, long maxBytes);
}
