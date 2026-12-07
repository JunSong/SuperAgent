package com.superagent.core.file;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Uploads in parts that haven't finished, in the current company (v0.4 §3: a Worker's {@code file_push} of a large
 * file goes in parts and carries on where it broke off). Each part's bytes are in the file store named; this keeps
 * how far each has come.
 */
public interface FileUploadStore {

    /**
     * {@code size}: what it will be in all; {@code received}: the bytes in so far, in {@code parts} parts; {@code storage}:
     * the file store the parts are in.
     */
    record Upload(String id, String owner, long size, long received, int parts, String storage, Instant createdAt) {
    }

    void create(Upload upload);

    Optional<Upload> find(String id);

    /** One more part in: only if it had {@code received} bytes still (another part didn't get there first). */
    boolean advance(String id, long received, long nowReceived);

    void delete(String id);

    /** Those started before {@code before}: given up on, when still here. */
    List<Upload> startedBefore(Instant before);
}
