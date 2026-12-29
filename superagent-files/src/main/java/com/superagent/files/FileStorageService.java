package com.superagent.files;

import com.superagent.api.file.FileStorageDto;
import com.superagent.core.audit.AuditRecorder;
import com.superagent.core.error.ConflictException;
import com.superagent.core.file.FileStore;
import com.superagent.core.file.FileStoreProvider;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Where Files keeps content. A <b>storage channel</b> is one kind of store (a plugin) at one fixed location — the
 * local disk, or a given bucket and prefix. Every file records its channel ({@link WorkFile#storage()}), and a
 * channel's location never changes: saving settings that point somewhere else opens a new channel and makes it the
 * one new files go to, while earlier channels stay readable for the files in them. Changing only credentials (a
 * rotated key) updates the channel in place.
 *
 * <p>Kept in the system settings: {@code files.storage.active}, {@code files.storage.channels} (the ids), and per
 * channel {@code files.storage.channel.<id>.type|created|<field>}; secrets encrypted.
 */
@Service
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);
    private static final String ACTIVE = "files.storage.active";
    private static final String CHANNELS = "files.storage.channels";
    private static final String TRASH_RETENTION = "files.trash.retention-days";
    private static final String MIGRATION = "files.storage.migration.";
    static final int DEFAULT_TRASH_RETENTION_DAYS = 30;
    static final int MAX_TRASH_RETENTION_DAYS = 3650;

    private final Map<String, FileStoreProvider> providers = new LinkedHashMap<>();
    private final SystemSettingStore settings;
    private final SecretCipher cipher;
    private final WorkFileStore files;
    /** Open stores by company and channel: channel ids (a kind's name, at first) repeat across companies. */
    private final Map<String, FileStore> open = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    /** Companies whose channel migration is running on this node. */
    private final Set<String> migrating = ConcurrentHashMap.newKeySet();
    private Executor migrationExecutor = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "file-storage-migration");
        thread.setDaemon(true);
        return thread;
    });
    private AuditRecorder audit; // null in tests: nothing to record

    public FileStorageService(List<FileStoreProvider> installed, SystemSettingStore settings, SecretCipher cipher,
                              WorkFileStore files) {
        installed.stream().sorted(Comparator.comparing((FileStoreProvider p) -> !WorkFile.INTERNAL.equals(p.type()))
                .thenComparing(FileStoreProvider::type)).forEach(p -> providers.put(p.type(), p));
        this.settings = settings;
        this.cipher = cipher;
        this.files = files;
    }

    /** One storage channel as saved. */
    private record Channel(String id, String type, Map<String, String> values, Instant createdAt) {
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(AuditRecorder audit) {
        this.audit = audit;
    }

    /** For tests: run the migration on the calling thread. */
    void setMigrationExecutor(Executor executor) {
        this.migrationExecutor = executor;
    }

    // --- for Files ---

    /** The channel new files go to: the chosen one, or the local disk (also when the chosen one's plugin is gone). */
    public String activeChannel() {
        String id = blank(settings.all().get(ACTIVE));
        if (id == null) {
            return WorkFile.INTERNAL;
        }
        Optional<Channel> c = channel(id);
        if (c.isEmpty() || !providers.containsKey(c.get().type())) {
            log.warn("file storage channel {} is chosen but unavailable; new files go to the local disk", id);
            return WorkFile.INTERNAL;
        }
        return id;
    }

    public FileStore active() {
        return store(activeChannel());
    }

    /** The kind of store new files go to: {@link WorkFile#INTERNAL} (this server's disk) or a plugin's type. */
    public String activeType() {
        String id = activeChannel();
        return channel(id).map(Channel::type).orElse(WorkFile.INTERNAL);
    }

    /** The store a channel's content is in, opened with that channel's own settings. */
    public FileStore store(String channelId) {
        return open.computeIfAbsent(openKey(channelId), k -> {
            String id = channelId;
            Channel c = channel(id).orElseThrow(() -> new IllegalStateException("没有这个文件存储渠道：" + id));
            FileStoreProvider p = providers.get(c.type());
            if (p == null) {
                throw new IllegalStateException("文件存储插件未安装：" + c.type());
            }
            return p.open(decrypted(p, c.values()));
        });
    }

    // --- for the admin page ---

    public FileStorageDto view() {
        recoverInterrupted();
        String active = activeChannel();
        List<Channel> all = channels();
        Map<String, Long> counts = files.countByStorage();
        Map<String, WorkFileStore.StorageUse> use = files.storageUse();
        long trashed = use.values().stream().mapToLong(WorkFileStore.StorageUse::trashBytes).sum();
        return new FileStorageDto(active, channel(active).map(Channel::type).orElse(WorkFile.INTERNAL),
                providers.values().stream().map(p -> {
                    Map<String, String> from = formSource(all.stream().filter(c -> c.type().equals(p.type())).toList())
                            .map(Channel::values).orElse(Map.of());
                    return new FileStorageDto.Provider(p.type(), p.label(), p.fields().stream().map(f -> {
                        String v = from.get(f.key());
                        return new FileStorageDto.Field(f.key(), f.label(), f.secret(), f.required(), f.placeholder(),
                                f.secret() ? null : v, v != null, f.locates());
                    }).toList());
                }).toList(),
                all.stream().map(c -> {
                    WorkFileStore.StorageUse u = use.get(c.id());
                    long liveFiles = u != null ? u.liveFiles() : counts.getOrDefault(c.id(), 0L);
                    long liveBytes = u != null ? u.liveBytes() : 0;
                    long trashFiles = u != null ? u.trashFiles() : 0;
                    long trashBytes = u != null ? u.trashBytes() : 0;
                    boolean movable = !c.id().equals(active) && !WorkFile.INTERNAL.equals(c.id())
                            && liveFiles + trashFiles == 0;
                    return new FileStorageDto.Channel(c.id(), c.type(), location(c), c.id().equals(active), liveFiles,
                            c.createdAt(), liveBytes, trashFiles, trashBytes, movable);
                }).toList(),
                files.storedBytes(), trashed, trashRetentionDays(), readMigration());
    }

    /** Writes, reads back and removes a small file with these settings; throws with what went wrong. */
    public void test(String type, Map<String, String> values) {
        FileStoreProvider p = provider(type);
        probe(p.open(decrypted(p, merged(p, values, base(p, values)))));
    }

    /** Writes, reads back and removes a small probe through the active channel; throws when it fails. */
    public void verifyActive() {
        probe(active());
    }

    /**
     * Checks the settings work, then makes them where new files go: the channel at that location if there is one
     * (its credentials updated), else a new channel. Existing files stay in their own channels.
     */
    public FileStorageDto save(String type, Map<String, String> values) {
        FileStoreProvider p = provider(type);
        synchronized (lock) {
            Optional<Channel> base = base(p, values);
            Map<String, String> stored = merged(p, values, base);
            probe(p.open(decrypted(p, stored)));
            String id;
            if (p.fields().isEmpty()) {
                id = p.type(); // a kind without settings (the local disk) is a single channel
            } else if (base.isPresent() && sameLocation(p, base.get().values(), stored)) {
                id = base.get().id();
            } else {
                id = p.type() + "-" + UUID.randomUUID().toString().substring(0, 6);
            }
            write(new Channel(id, p.type(), stored, base.filter(b -> b.id().equals(id)).map(Channel::createdAt)
                    .orElse(Instant.now())));
            settings.put(ACTIVE, id);
            open.remove(openKey(id)); // reopened with the new settings
            log.info("new files now go to storage channel {} ({})", id, p.type());
        }
        return view();
    }

    // --- trash retention ---

    /** How long a deleted file stays in the trash before it is purged; 0 keeps it for good. */
    public int trashRetentionDays() {
        String v = blank(settings.all().get(TRASH_RETENTION));
        if (v == null) {
            return DEFAULT_TRASH_RETENTION_DAYS;
        }
        try {
            return Math.max(0, Math.min(MAX_TRASH_RETENTION_DAYS, Integer.parseInt(v)));
        } catch (NumberFormatException e) {
            return DEFAULT_TRASH_RETENTION_DAYS;
        }
    }

    public FileStorageDto saveTrashRetention(Integer days, String actor) {
        if (days == null || days < 0 || days > MAX_TRASH_RETENTION_DAYS) {
            throw new IllegalArgumentException("回收站保留天数须在 0 到 " + MAX_TRASH_RETENTION_DAYS + " 之间（0 表示一直保留）");
        }
        settings.put(TRASH_RETENTION, String.valueOf(days));
        record(actor, "files.trash.retention", "storage", null, null, "保留 " + days + " 天");
        return view();
    }

    // --- channel migration and retirement ---

    /**
     * Starts moving every file of {@code from} (live and in the trash) to the active channel in the background.
     * Each file is copied, read back and compared before the file points at the new channel; the old content is
     * removed afterwards. One migration per company at a time.
     */
    public FileStorageDto startMigration(String from, String actor) {
        String company = TenantContext.require();
        String to = activeChannel();
        if (from == null || from.isBlank()) {
            throw new IllegalArgumentException("请选择要迁移的存储渠道");
        }
        if (from.equals(to)) {
            throw new IllegalArgumentException("这个渠道已经是当前正在使用的渠道，不需要迁移");
        }
        if (channel(from).isEmpty()) {
            throw new IllegalArgumentException("没有这个文件存储渠道：" + from);
        }
        recoverInterrupted();
        if (!migrating.add(company)) {
            throw new ConflictException("已有一次存储渠道迁移正在进行，等它结束再开始");
        }
        try {
            int total = files.listByStorage(from).size();
            FileStorageDto.Migration m = new FileStorageDto.Migration(UUID.randomUUID().toString(), from, to, "running",
                    total, 0, 0, "", actor == null ? "" : actor, Instant.now(), null);
            writeMigration(m);
            record(actor, "files.storage.migrate", "storage", from, channelLabel(from),
                    "迁移 " + total + " 个文件到 " + channelLabel(to));
            migrationExecutor.execute(() -> TenantContext.run(company, () -> runMigration(company, m)));
        } catch (RuntimeException e) {
            migrating.remove(company);
            throw e;
        }
        return view();
    }

    private void runMigration(String company, FileStorageDto.Migration m) {
        long moved = 0;
        long failed = 0;
        String lastError = "";
        try {
            FileStore src = store(m.from());
            FileStore dst = store(m.to());
            for (WorkFile f : files.listByStorage(m.from())) {
                try {
                    copyFile(src, dst, f);
                    files.save(f.withStorage(m.to()));
                    try {
                        src.delete(f.location());
                    } catch (IOException | RuntimeException e) {
                        log.warn("old content of file {} left in channel {}: {}", f.id(), m.from(), e.getMessage());
                    }
                    moved++;
                } catch (IOException | RuntimeException e) {
                    failed++;
                    lastError = f.name() + "：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    log.warn("moving file {} from {} to {} failed: {}", f.id(), m.from(), m.to(), e.getMessage());
                }
                writeMigration(new FileStorageDto.Migration(m.id(), m.from(), m.to(), "running", m.total(), moved,
                        failed, lastError, m.startedBy(), m.startedAt(), null));
            }
            String status = failed == 0 ? "done" : "failed";
            writeMigration(new FileStorageDto.Migration(m.id(), m.from(), m.to(), status, m.total(), moved, failed,
                    lastError, m.startedBy(), m.startedAt(), Instant.now()));
            record(m.startedBy(), "files.storage.migrate", "storage", m.from(), channelLabel(m.from()),
                    status + "：" + moved + "/" + m.total() + (failed > 0 ? "，失败 " + failed + "：" + lastError : ""));
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            writeMigration(new FileStorageDto.Migration(m.id(), m.from(), m.to(), "failed", m.total(), moved, failed,
                    msg, m.startedBy(), m.startedAt(), Instant.now()));
            log.warn("storage migration {} -> {} failed: {}", m.from(), m.to(), msg);
        } finally {
            migrating.remove(company);
        }
    }

    /** Copies one file's content to {@code dst} and checks the copy reads back with the same SHA-256. */
    private static void copyFile(FileStore src, FileStore dst, WorkFile f) throws IOException {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("superagent-move-", ".tmp");
            MessageDigest digest = digest();
            try (InputStream in = src.open(f.location()); OutputStream out = Files.newOutputStream(tmp)) {
                copy(in, out, digest);
            }
            dst.put(f.location(), tmp, f.mimeType() == null ? "application/octet-stream" : f.mimeType());
            MessageDigest check = digest();
            try (InputStream in = dst.open(f.location())) {
                copy(in, OutputStream.nullOutputStream(), check);
            }
            if (!Arrays.equals(digest.digest(), check.digest())) {
                throw new IOException("校验失败：迁移后的内容与原来不一致");
            }
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // a temp file left behind is harmless
                }
            }
        }
    }

    private static void copy(InputStream in, OutputStream out, MessageDigest digest) throws IOException {
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) {
            digest.update(buf, 0, n);
            out.write(buf, 0, n);
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Removes a channel no file refers to any more; the active and local channels stay. */
    public FileStorageDto deleteChannel(String id, String actor) {
        if (WorkFile.INTERNAL.equals(id)) {
            throw new IllegalArgumentException("本地磁盘渠道不能下线");
        }
        Optional<Channel> c = channel(id);
        if (c.isEmpty()) {
            throw new IllegalArgumentException("没有这个文件存储渠道：" + id);
        }
        if (id.equals(activeChannel())) {
            throw new ConflictException("这是当前正在使用的存储渠道，请先切换到别的渠道再下线");
        }
        List<WorkFile> still = files.listByStorage(id);
        if (!still.isEmpty()) {
            throw new ConflictException("这个渠道里还有 " + still.size() + " 个文件（含回收站），先把它们迁移到当前渠道再下线");
        }
        synchronized (lock) {
            FileStoreProvider p = providers.get(c.get().type());
            if (p != null) {
                p.fields().forEach(f -> settings.put(key(id, f.key()), ""));
            }
            settings.put(key(id, "type"), "");
            settings.put(key(id, "created"), "");
            List<String> rest = new ArrayList<>(ids());
            rest.remove(id);
            settings.put(CHANNELS, String.join(",", rest));
            open.remove(openKey(id));
        }
        record(actor, "files.storage.channel.delete", "storage", id, channelLabel(id), "");
        return view();
    }

    private String channelLabel(String id) {
        return channel(id).map(c -> c.type() + " " + id).orElse(id);
    }

    private void recoverInterrupted() {
        Optional<String> company = TenantContext.current();
        if (company.isEmpty() || migrating.contains(company.get())) {
            return;
        }
        FileStorageDto.Migration m = readMigration();
        if (m != null && "running".equals(m.status())) {
            writeMigration(new FileStorageDto.Migration(m.id(), m.from(), m.to(), "failed", m.total(), m.moved(),
                    m.failed(), "服务重启，迁移已中断，可以重新开始", m.startedBy(), m.startedAt(), Instant.now()));
        }
    }

    private FileStorageDto.Migration readMigration() {
        Map<String, String> all = settings.all();
        String id = blank(all.get(MIGRATION + "id"));
        if (id == null) {
            return null;
        }
        return new FileStorageDto.Migration(id, nz(all.get(MIGRATION + "from")), nz(all.get(MIGRATION + "to")),
                nz(all.get(MIGRATION + "status")), number(all.get(MIGRATION + "total")),
                number(all.get(MIGRATION + "moved")), number(all.get(MIGRATION + "failed")),
                nz(all.get(MIGRATION + "error")), nz(all.get(MIGRATION + "startedBy")),
                instant(all.get(MIGRATION + "startedAt")), instant(all.get(MIGRATION + "finishedAt")));
    }

    private void writeMigration(FileStorageDto.Migration m) {
        settings.put(MIGRATION + "id", m.id());
        settings.put(MIGRATION + "from", m.from());
        settings.put(MIGRATION + "to", m.to());
        settings.put(MIGRATION + "status", m.status());
        settings.put(MIGRATION + "total", String.valueOf(m.total()));
        settings.put(MIGRATION + "moved", String.valueOf(m.moved()));
        settings.put(MIGRATION + "failed", String.valueOf(m.failed()));
        settings.put(MIGRATION + "error", m.lastError() == null ? "" : m.lastError());
        settings.put(MIGRATION + "startedBy", m.startedBy() == null ? "" : m.startedBy());
        settings.put(MIGRATION + "startedAt", m.startedAt() == null ? "" : m.startedAt().toString());
        settings.put(MIGRATION + "finishedAt", m.finishedAt() == null ? "" : m.finishedAt().toString());
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static long number(String value) {
        try {
            return value == null || value.isBlank() ? 0 : Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Instant instant(String value) {
        try {
            return value == null || value.isBlank() ? null : Instant.parse(value.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void record(String actor, String action, String targetType, String targetId, String targetName,
                        String detail) {
        if (audit != null) {
            audit.record(actor == null || actor.isBlank() ? AuditRecorder.SYSTEM : actor, action, targetType,
                    targetId, targetName, detail);
        }
    }

    // --- channels ---

    private List<Channel> channels() {
        List<Channel> out = new ArrayList<>();
        for (String id : ids()) {
            channel(id).ifPresent(out::add);
        }
        return out;
    }

    private List<String> ids() {
        String raw = blank(settings.all().get(CHANNELS));
        return raw == null ? List.of(WorkFile.INTERNAL) : Arrays.stream(raw.split(",")).filter(s -> !s.isBlank()).toList();
    }

    private Optional<Channel> channel(String id) {
        if (WorkFile.INTERNAL.equals(id)) {
            return Optional.of(new Channel(WorkFile.INTERNAL, WorkFile.INTERNAL, Map.of(), Instant.EPOCH));
        }
        Map<String, String> all = settings.all();
        String type = blank(all.get(key(id, "type")));
        if (type == null) {
            return Optional.empty();
        }
        Map<String, String> values = new LinkedHashMap<>();
        FileStoreProvider p = providers.get(type);
        if (p != null) {
            p.fields().forEach(f -> {
                String v = blank(all.get(key(id, f.key())));
                if (v != null) {
                    values.put(f.key(), v);
                }
            });
        }
        String created = blank(all.get(key(id, "created")));
        return Optional.of(new Channel(id, type, values, created == null ? Instant.EPOCH : Instant.parse(created)));
    }

    private void write(Channel c) {
        if (WorkFile.INTERNAL.equals(c.id())) {
            return;
        }
        settings.put(key(c.id(), "type"), c.type());
        settings.put(key(c.id(), "created"), c.createdAt().toString());
        providers.get(c.type()).fields().forEach(f -> settings.put(key(c.id(), f.key()), c.values().get(f.key())));
        List<String> ids = new ArrayList<>(ids());
        if (!ids.contains(c.id())) {
            ids.add(c.id());
            settings.put(CHANNELS, String.join(",", ids));
        }
    }

    /**
     * What the given settings build on: the channel of this kind already at that location (switching back to it, or
     * rotating its key), else the channel in use when it's this kind, else this kind's most recent — the form was
     * filled from the same one, so its "blank keeps the saved secret" means that channel's secret.
     */
    private Optional<Channel> base(FileStoreProvider p, Map<String, String> values) {
        List<Channel> mine = channels().stream().filter(c -> c.type().equals(p.type())).toList();
        Map<String, String> given = values == null ? Map.of() : values;
        return mine.stream().filter(c -> sameLocation(p, c.values(), given)).findFirst()
                .or(() -> formSource(mine));
    }

    private Optional<Channel> formSource(List<Channel> ofOneKind) {
        String active = activeChannel();
        return ofOneKind.stream().filter(c -> c.id().equals(active)).findFirst()
                .or(() -> ofOneKind.stream().max(Comparator.comparing(Channel::createdAt)));
    }

    private static boolean sameLocation(FileStoreProvider p, Map<String, String> a, Map<String, String> b) {
        return p.fields().stream().filter(FileStoreProvider.Field::locates)
                .allMatch(f -> Objects.equals(blank(a.get(f.key())), blank(b.get(f.key()))));
    }

    /** The settings to store: as given, a blank secret keeping the base's; required ones must be there. */
    private Map<String, String> merged(FileStoreProvider p, Map<String, String> values, Optional<Channel> base) {
        Map<String, String> out = new LinkedHashMap<>();
        for (FileStoreProvider.Field f : p.fields()) {
            String v = blank(values == null ? null : values.get(f.key()));
            if (f.secret()) {
                v = v != null ? cipher.encrypt(v) : base.map(b -> b.values().get(f.key())).orElse(null);
            }
            if (v == null && f.required()) {
                throw new IllegalArgumentException("请填写「" + f.label() + "」");
            }
            if (v != null) {
                out.put(f.key(), v);
            }
        }
        return out;
    }

    private Map<String, String> decrypted(FileStoreProvider p, Map<String, String> stored) {
        Map<String, String> out = new HashMap<>(stored);
        p.fields().stream().filter(FileStoreProvider.Field::secret).forEach(f -> {
            if (out.containsKey(f.key())) {
                out.put(f.key(), cipher.decrypt(out.get(f.key())));
            }
        });
        return out;
    }

    private Map<String, String> location(Channel c) {
        FileStoreProvider p = providers.get(c.type());
        Map<String, String> out = new LinkedHashMap<>();
        if (p != null) {
            p.fields().stream().filter(FileStoreProvider.Field::locates)
                    .forEach(f -> { if (c.values().containsKey(f.key())) out.put(f.key(), c.values().get(f.key())); });
        }
        return out;
    }

    private static String openKey(String channelId) {
        return TenantContext.require() + "/" + channelId;
    }

    private FileStoreProvider provider(String type) {
        FileStoreProvider p = type == null ? null : providers.get(type);
        if (p == null) {
            throw new IllegalArgumentException("Unknown storage type: " + type);
        }
        return p;
    }

    private static void probe(FileStore store) {
        String id = "superagent-probe-" + UUID.randomUUID();
        Path tmp = null;
        try {
            tmp = Files.createTempFile("superagent-probe-", ".txt");
            byte[] body = ("superagent storage check " + id).getBytes(StandardCharsets.UTF_8);
            Files.write(tmp, body);
            store.put(id, tmp, "text/plain");
            try (InputStream in = store.open(id)) {
                if (!Arrays.equals(in.readAllBytes(), body)) {
                    throw new IllegalArgumentException("存储连接测试失败：读回的内容与写入的不一致");
                }
            }
            store.delete(id);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("存储连接测试失败：" + (e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage()), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // a temp file left behind is harmless
                }
            }
        }
    }

    private static String key(String channelId, String field) {
        return "files.storage.channel." + channelId + "." + field;
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }
}
