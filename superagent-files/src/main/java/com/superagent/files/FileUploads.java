package com.superagent.files;

import com.superagent.core.error.ConflictException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.FileStore;
import com.superagent.core.file.FileUploadStore;
import com.superagent.core.file.FileUploadStore.Upload;
import com.superagent.runtime.mcp.McpGrants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;

/**
 * A run's {@code file_push} of a large file, in parts (v0.4 §3): started with its size, then each part from where the
 * last one left off, then finished into Files as a single push would be. Each part goes into the file store as it
 * comes and how far it has come is in the database, so a connection that broke, or a restart or another instance of
 * this server, carries on from there. One given up on is cleared a day on.
 */
@Service
public class FileUploads {

    private static final Logger log = LoggerFactory.getLogger(FileUploads.class);
    static final Duration ABANDONED = Duration.ofHours(24);

    private final FileUploadStore uploads;
    private final FileService files;
    private final FileStorageService storage;
    private final FileMcpTools tools;

    public FileUploads(FileUploadStore uploads, FileService files, FileStorageService storage, FileMcpTools tools) {
        this.uploads = uploads;
        this.files = files;
        this.storage = storage;
        this.tools = tools;
    }

    /** A new upload of {@code size} bytes by the run's user. */
    public Upload start(McpGrants.Grant grant, long size) {
        String owner = owner(grant);
        if (!grant.offers("mcp__" + McpGrants.FILES_SERVER + "__file_push")) {
            throw new com.superagent.core.error.ForbiddenException("这次运行不能存取文件");
        }
        if (size < 0 || size > files.maxBytes()) {
            throw new IllegalArgumentException("文件超过 " + files.maxBytes() / 1024 / 1024 + " MB 上限");
        }
        clearAbandoned();
        Upload u = new Upload(UUID.randomUUID().toString(), owner, size, 0, 0, storage.activeChannel(), Instant.now());
        uploads.create(u);
        return u;
    }

    /** How far it has come: where the next part starts. */
    public Upload status(McpGrants.Grant grant, String id) {
        String owner = owner(grant);
        return uploads.find(id).filter(u -> u.owner().equals(owner))
                .orElseThrow(() -> new NotFoundException("没有这个上传（可能已作废）：" + id));
    }

    /** The part starting at {@code offset}: taken only from where it is now (otherwise a conflict saying where). */
    public Upload append(McpGrants.Grant grant, String id, long offset, InputStream part) {
        Upload u = status(grant, id);
        if (offset != u.received()) {
            throw new ConflictException("上传已收到 " + u.received() + " 字节，下一块应从这里开始");
        }
        String partId = partId(u.id(), u.parts());
        Path tmp = null;
        try {
            tmp = Files.createTempFile(files.staging(), "part-", ".tmp");
            long n = copy(part, tmp, u.size() - u.received());
            if (n == 0 && u.size() > u.received()) {
                throw new IllegalArgumentException("这一块是空的");
            }
            FileStore store = storage.store(u.storage());
            store.put(partId, tmp, "application/octet-stream");
            if (!uploads.advance(u.id(), u.received(), u.received() + n)) {
                throw new ConflictException("这一块已经由另一个请求收到了");
            }
            return status(grant, id);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot keep part " + partId, e);
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** All in: into Files as {@link FileMcpTools#push} puts a file, and the parts go. */
    public String finish(McpGrants.Grant grant, String id, String name, String replaceId, List<String> tags, String folder) {
        Upload u = status(grant, id);
        if (u.received() != u.size()) {
            throw new IllegalArgumentException("还没传完：已收到 " + u.received() + " / " + u.size() + " 字节");
        }
        String said = tools.push(grant, name, joined(u), replaceId, tags, folder);
        drop(u);
        log.info("upload {} of {} ({}, {} bytes) in {} parts: delivered", u.id(), u.owner(), name, u.size(), u.parts());
        return said;
    }

    /** The parts read one after another, each opened only when the one before has been read. */
    private InputStream joined(Upload u) {
        FileStore store = storage.store(u.storage());
        Enumeration<InputStream> parts = new Enumeration<>() {
            int next = 0;

            @Override
            public boolean hasMoreElements() {
                return next < u.parts();
            }

            @Override
            public InputStream nextElement() {
                try {
                    return store.open(partId(u.id(), next++));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        return new SequenceInputStream(parts);
    }

    private void clearAbandoned() {
        for (Upload u : uploads.startedBefore(Instant.now().minus(ABANDONED))) {
            drop(u);
            log.info("upload {} of {} given up on at {} of {} bytes: cleared", u.id(), u.owner(), u.received(), u.size());
        }
    }

    private void drop(Upload u) {
        uploads.delete(u.id());
        FileStore store = storage.store(u.storage());
        for (int i = 0; i < u.parts(); i++) {
            try {
                store.delete(partId(u.id(), i));
            } catch (IOException e) {
                log.warn("upload {}: part {} not removed: {}", u.id(), i, e.getMessage()); // only bytes nothing names
            }
        }
    }

    /** At most {@code max} bytes of {@code in} into {@code target}: a part may not take the upload past its size. */
    private static long copy(InputStream in, Path target, long max) throws IOException {
        long total = 0;
        try (in; OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > max) {
                    throw new IllegalArgumentException("这一块超出了开始时说的文件大小");
                }
                out.write(buf, 0, n);
            }
        }
        return total;
    }

    static String partId(String upload, int part) {
        return "upload-" + upload + "-" + part;
    }

    private static String owner(McpGrants.Grant grant) {
        if (grant.owner() == null || grant.owner().isBlank()) {
            throw new com.superagent.core.error.ForbiddenException("文件需要登录用户，本次运行没有关联用户");
        }
        return grant.owner();
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                log.debug("staging {} not removed: {}", p, e.getMessage());
            }
        }
    }
}
