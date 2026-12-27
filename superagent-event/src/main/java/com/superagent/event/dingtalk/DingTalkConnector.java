package com.superagent.event.dingtalk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelSendException;
import com.superagent.core.channel.ChannelSender;
import com.superagent.core.integration.IntegrationChanged;
import com.superagent.core.tenant.CompanyStarted;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.event.InboxService;
import com.superagent.event.channel.ChannelCapabilities;
import com.superagent.event.channel.ChannelAddressing;
import com.superagent.event.channel.ChannelConnector;
import com.superagent.event.channel.ChannelIdentityService;
import com.superagent.event.channel.ChannelIds;
import com.superagent.event.channel.ChannelLeaseService;
import com.superagent.event.channel.ChannelMediaService;
import com.superagent.event.channel.ChannelWebhook;
import com.superagent.platform.integration.ChannelModeService;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The company's DingTalk app (System Settings → integrations), connected in Stream mode: the server dials out to
 * DingTalk over a WebSocket, so no public callback is needed. Works like the Feishu connector: one app for
 * everyone, employees matched to their DingTalk account by phone (else they DM the bot "绑定 &lt;code&gt;"), and
 * alerts sent back to each employee through the bot.
 *
 * <p>DingTalk only hands a bot the messages meant for it: a one-to-one chat with the bot, or a group message that
 * @-mentions it. Such a message is the sender talking to their SuperAgent; anyone else it @-mentions who is linked
 * gets it too. Every message must be acknowledged at once, or DingTalk sends it again.
 *
 * <p>Each company has its own app and so its own connection, kept by company; everything a connection does runs
 * as its company.
 */
@Component
public class DingTalkConnector implements SmartLifecycle, ChannelConnector, ChannelSender, ChannelWebhook {

    private static final Logger log = LoggerFactory.getLogger(DingTalkConnector.class);
    static final String BOT_TOPIC = "/v1.0/im/bot/messages/get";
    private static final Duration HINT_EVERY = Duration.ofHours(6);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final IntegrationService integrations;
    private final ChannelModeService modes;
    private final EventSourceStore links;
    private final ChannelIdentityService identities;
    private final UserStore users;
    private final InboxService inbox;
    private final ChannelMediaService mediaService;
    private final ChannelAddressing addressing;
    private com.superagent.event.channel.ChannelHealthService health; // null in tests
    private ChannelLeaseService lease; // null in tests and on a single instance
    private CompanyService companies; // for the lease retry pass; null in tests
    private final ScheduledExecutorService leaseTicker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dingtalk-lease");
        t.setDaemon(true);
        return t;
    });
    private final String api;
    private final String oapi;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService work = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "dingtalk-inbox");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dingtalk-sync");
        t.setDaemon(true);
        return t;
    });
    /** companyId → that company's live connection. */
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    /** Company id → a client-only connection for signed webhook pushes (no stream). */
    private final Map<String, Connection> webhookConnections = new ConcurrentHashMap<>();
    private final Map<String, Object> reconnecting = new ConcurrentHashMap<>();
    private volatile boolean running;

    /** A company's live app: its credentials, an access token kept fresh, and the stream socket. */
    final class Connection {
        final String companyId;
        final String clientId;
        final String clientSecret;
        volatile WebSocket socket;
        volatile String token;
        volatile Instant tokenUntil = Instant.EPOCH;
        volatile boolean closed;
        boolean webhook; // signed pushes through the callback URL, no stream
        volatile long leaseVersion; // fencing version this connection was opened with
        int attempts;

        Connection(String companyId, String clientId, String clientSecret) {
            this.companyId = companyId;
            this.clientId = clientId;
            this.clientSecret = clientSecret;
        }

        synchronized String token() throws IOException, InterruptedException {
            if (token == null || Instant.now().isAfter(tokenUntil)) {
                JsonNode r = post(api + "/v1.0/oauth2/accessToken", null,
                        JSON.createObjectNode().put("appKey", clientId).put("appSecret", clientSecret));
                token = r.path("accessToken").asText(null);
                if (token == null) {
                    throw new IOException("钉钉没有返回 access token：" + r);
                }
                tokenUntil = Instant.now().plusSeconds(Math.max(60, r.path("expireIn").asLong(7200) - 300));
            }
            return token;
        }
    }

    public DingTalkConnector(IntegrationService integrations, ChannelModeService modes, EventSourceStore links,
                             ChannelIdentityService identities, UserStore users, InboxService inbox,
                             ChannelMediaService mediaService, ChannelAddressing addressing,
                             @Value("${superagent.dingtalk.api-url:https://api.dingtalk.com}") String api,
                             @Value("${superagent.dingtalk.oapi-url:https://oapi.dingtalk.com}") String oapi) {
        this.integrations = integrations;
        this.modes = modes;
        this.links = links;
        this.identities = identities;
        this.users = users;
        this.inbox = inbox;
        this.mediaService = mediaService;
        this.addressing = addressing;
        this.api = trim(api);
        this.oapi = trim(oapi);
        inbox.registerNotifier(EventSource.DINGTALK, this::notifyOwner);
    }

    @Override
    public String type() {
        return EventSource.DINGTALK;
    }

    @Override
    public ChannelCapabilities capabilities() {
        return ChannelCapabilities.of(type());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHealth(com.superagent.event.channel.ChannelHealthService health) {
        this.health = health;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLease(ChannelLeaseService lease) {
        this.lease = lease;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCompanies(CompanyService companies) {
        this.companies = companies;
    }

    private static String trim(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    @EventListener
    public void onCompanyStarted(CompanyStarted started) {
        if (running) {
            work.execute(TenantContext.wrap(this::reconnect));
        }
    }

    /** Published inside the company whose app changed: only that company's connection is redone. */
    @EventListener
    public void onChanged(IntegrationChanged changed) {
        if (IntegrationService.DINGTALK.equals(changed.key()) && running && TenantContext.current().isPresent()) {
            webhookConnections.remove(TenantContext.require());
            work.execute(TenantContext.wrap(this::reconnect));
        }
    }

    /** The current company's connection: closes the old one and opens one if its app is set up. */
    void reconnect() {
        String companyId = TenantContext.require();
        synchronized (reconnecting.computeIfAbsent(companyId, k -> new Object())) {
            disconnect(connections.remove(companyId));
            if (!modes.longConnection(EventSource.DINGTALK)) {
                setStatus(companyId, "webhook", null); // events arrive on the callback URL instead
                return;
            }
            long leaseVersion = 0;
            if (lease != null) {
                leaseVersion = lease.acquire(EventSource.DINGTALK);
                if (leaseVersion == 0) {
                    setStatus(companyId, "connecting", "另一个实例持有这条连接");
                    return;
                }
            }
            if (integrations.ready(IntegrationService.DINGTALK)) {
                String id = integrations.value(IntegrationService.DINGTALK, "clientId").orElse(null);
                String secret = integrations.value(IntegrationService.DINGTALK, "clientSecret").orElse(null);
                if (id == null || secret == null) {
                    setStatus(companyId, "error", "Client Secret 无法读取，请在系统设置里重新填写");
                    return;
                }
                Connection conn = new Connection(companyId, id, secret);
                conn.leaseVersion = leaseVersion;
                connections.put(companyId, conn);
                open(conn);
            }
        }
    }

    /** The current company's connection, if it has one. */
    Connection connection() {
        return connections.get(TenantContext.require());
    }

    private boolean live(Connection conn) {
        return conn.webhook || connections.get(conn.companyId) == conn;
    }

    private static void disconnect(Connection conn) {
        if (conn != null) {
            conn.closed = true;
            WebSocket s = conn.socket;
            if (s != null) {
                s.abort();
            }
        }
    }

    /** Checks the credentials, asks for a stream endpoint, and opens the socket; retries with backoff on failure. */
    private void open(Connection conn) {
        if (conn.closed || !live(conn)) {
            return;
        }
        setStatus(conn.companyId, "connecting", null);
        try {
            conn.token();
            ObjectNode req = JSON.createObjectNode().put("clientId", conn.clientId).put("clientSecret", conn.clientSecret)
                    .put("ua", "superagent").put("localIp", "");
            req.putArray("subscriptions").addObject().put("type", "CALLBACK").put("topic", BOT_TOPIC);
            JsonNode ep = post(api + "/v1.0/gateway/connections/open", null, req);
            String endpoint = ep.path("endpoint").asText(null);
            String ticket = ep.path("ticket").asText(null);
            if (endpoint == null || ticket == null) {
                throw new IOException("钉钉没有返回 Stream 地址：" + ep);
            }
            conn.socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
                    .buildAsync(URI.create(endpoint + "?ticket=" + URLEncoder.encode(ticket, StandardCharsets.UTF_8)),
                            new Listener(conn)).get(20, TimeUnit.SECONDS);
            conn.attempts = 0;
            setStatus(conn.companyId, "connected", null);
            log.info("dingtalk app {} connected for company {}", conn.clientId, conn.companyId);
            work.execute(() -> TenantContext.run(conn.companyId, () -> syncIdentities(conn)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            setStatus(conn.companyId, "error", describe(e));
            retry(conn);
        }
    }

    private void retry(Connection conn) {
        if (conn.closed || !live(conn) || !running) {
            return;
        }
        long wait = Math.min(300, 5L << Math.min(conn.attempts++, 6)); // 5s, 10s, … up to 5 min
        ticker.schedule(() -> TenantContext.run(conn.companyId, () -> open(conn)), wait, TimeUnit.SECONDS);
    }

    /** Frames arrive as text, possibly in parts; each whole one is acknowledged and handled off the socket thread. */
    private final class Listener implements WebSocket.Listener {
        private final Connection conn;
        private final StringBuilder buf = new StringBuilder();

        Listener(Connection conn) {
            this.conn = conn;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String frame = buf.toString();
                buf.setLength(0);
                handleFrame(conn, ws, frame);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            if (!conn.closed && live(conn)) {
                log.info("dingtalk stream closed for company {} ({} {}), reconnecting", conn.companyId, status, reason);
                setStatus(conn.companyId, "connecting", null);
                retry(conn);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            if (!conn.closed && live(conn)) {
                setStatus(conn.companyId, "error", "连接中断：" + error.getMessage());
                retry(conn);
            }
        }
    }

    void handleFrame(Connection conn, WebSocket ws, String frame) {
        JsonNode f;
        try {
            f = JSON.readTree(frame);
        } catch (IOException e) {
            log.warn("dingtalk: unreadable frame dropped");
            return;
        }
        String type = f.path("type").asText("");
        String topic = f.path("headers").path("topic").asText("");
        String messageId = f.path("headers").path("messageId").asText("");
        if ("SYSTEM".equals(type)) {
            if ("ping".equals(topic)) {
                ack(ws, messageId, f.path("data").asText(""));
            } else if ("disconnect".equals(topic)) {
                log.info("dingtalk asked to reconnect");
                ws.abort(); // onClose / onError won't fire after abort: reconnect ourselves
                retry(conn);
            }
            return;
        }
        ack(ws, messageId, "{\"response\":null}"); // at once: DingTalk resends what isn't acknowledged in time
        if (BOT_TOPIC.equals(topic)) {
            String data = f.path("data").asText("");
            work.execute(() -> TenantContext.run(conn.companyId, () -> receive(conn, data)));
        }
    }

    private static void ack(WebSocket ws, String messageId, String data) {
        ObjectNode a = JSON.createObjectNode().put("code", 200).put("message", "OK").put("data", data);
        a.putObject("headers").put("contentType", "application/json").put("messageId", messageId);
        ws.sendText(a.toString(), true);
    }

    // --- webhook transport ---

    @Override
    public String verify(String companyId, Map<String, String> query) {
        return null; // DingTalk has no GET check; every push is signed
    }

    @Override
    public String receive(String companyId, Map<String, String> query, String body) {
        return receive(companyId, query, Map.of(), body);
    }

    /**
     * A signed callback push: sha1 over token, timestamp, nonce and the encrypted payload, then AES with the robot's
     * AesKey. The decrypted body is the same message JSON the stream carries, so it goes through the same handler.
     */
    @Override
    public String receive(String companyId, Map<String, String> query, Map<String, String> headers, String body) {
        return TenantContext.call(companyId, () -> {
            if (!integrations.ready(IntegrationService.DINGTALK) || modes.longConnection(EventSource.DINGTALK)) {
                return "";
            }
            String token = integrations.value(IntegrationService.DINGTALK, "callbackToken").orElse(null);
            String aesKey = integrations.value(IntegrationService.DINGTALK, "callbackAesKey").orElse(null);
            if (token == null || aesKey == null) {
                return "";
            }
            try {
                JsonNode root = JSON.readTree(body == null ? "{}" : body);
                String encrypted = root.path("encrypt").asText("");
                if (encrypted.isEmpty() || !signatureMatches(token, query.get("timestamp"), query.get("nonce"),
                        encrypted, query.get("signature"))) {
                    return "";
                }
                receive(webhookConnection(companyId), decrypt(aesKey, encrypted));
            } catch (Exception e) {
                log.warn("dingtalk webhook: {}", e.getMessage());
            }
            return "";
        });
    }

    private Connection webhookConnection(String companyId) {
        return webhookConnections.computeIfAbsent(companyId, id -> {
            Connection conn = new Connection(id,
                    integrations.value(IntegrationService.DINGTALK, "clientId").orElse(""),
                    integrations.value(IntegrationService.DINGTALK, "clientSecret").orElse(""));
            conn.webhook = true;
            return conn;
        });
    }

    /** DingTalk's callback proof: sort token, timestamp, nonce and the payload, join, SHA-1, hex. */
    static boolean signatureMatches(String token, String timestamp, String nonce, String payload,
                                    String signature) {
        if (timestamp == null || nonce == null || signature == null) {
            return false;
        }
        String[] parts = {token, timestamp, nonce, payload == null ? "" : payload};
        Arrays.sort(parts);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(String.join("", parts).getBytes(StandardCharsets.UTF_8));
            String expected = HexFormat.of().formatHex(digest);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    signature.toLowerCase().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** AES-256-CBC with the robot's AesKey, IV being its first 16 bytes. */
    static String decrypt(String aesKey, String encrypted) {
        try {
            String padded = aesKey.length() % 4 == 0 ? aesKey : aesKey + "=".repeat(4 - aesKey.length() % 4);
            byte[] key = Base64.getUrlDecoder().decode(padded);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(key, "AES"),
                    new javax.crypto.spec.IvParameterSpec(Arrays.copyOfRange(key, 0, 16)));
            byte[] plain = cipher.doFinal(Base64.getDecoder().decode(encrypted));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalArgumentException("钉钉回调无法解密", e);
        }
    }

    // --- who is who ---

    /** Links every employee with a phone number to their DingTalk account (userid), one lookup each. */
    void syncIdentities(Connection conn) {
        int linked = 0;
        for (User u : users.listUsers()) {
            String mobile = mobile(u.phone());
            if (!u.enabled() || mobile == null || !live(conn)) {
                continue;
            }
            EventSource cur = links.find(u.id(), EventSource.DINGTALK).orElse(null);
            if (cur != null && cur.linkedTo(conn.clientId)) {
                continue; // already linked under this app (maybe by a bind code)
            }
            try {
                JsonNode r = post(oapi + "/topapi/v2/user/getbymobile?access_token=" + conn.token(), null,
                        JSON.createObjectNode().put("mobile", mobile));
                String userId = r.path("result").path("userid").asText("");
                if (!userId.isEmpty()
                        && identities.link(EventSource.DINGTALK, conn.clientId, u.id(), userId, false)) {
                    linked++;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException e) {
                log.warn("dingtalk: can't match {} by phone (does the app have the contact permission?): {}",
                        u.username(), e.getMessage());
                return;
            }
        }
        Set<String> active = new java.util.HashSet<>();
        for (User u : users.listUsers()) {
            if (u.enabled()) {
                active.add(u.id());
            }
        }
        int cleared = identities.prune(EventSource.DINGTALK, conn.clientId, active);
        if (linked > 0) {
            log.info("dingtalk: linked {} employees by phone", linked);
        }
        if (cleared > 0) {
            log.info("dingtalk: unlinked {} employees who are disabled or gone", cleared);
        }
    }

    private Optional<String> ownerOf(Connection conn, String userId) {
        return identities.ownerOf(EventSource.DINGTALK, conn.clientId, userId);
    }

    // --- receiving ---

    void receive(Connection conn, String data) {
        try {
            if (!live(conn)) {
                return;
            }
            JsonNode m = JSON.readTree(data);
            String sender = m.path("senderStaffId").asText("");
            String text = text(m);
            boolean single = "1".equals(m.path("conversationType").asText());
            if (sender.isEmpty()) {
                return;
            }
            if (single && bind(conn, sender, text)) {
                return;
            }
            String senderOwner = ownerOf(conn, sender).orElse(null);
            String msgId = m.path("msgId").asText(UUID.randomUUID().toString());
            String chatId = m.path("conversationId").asText(null);
            Set<String> mentioned = new LinkedHashSet<>();
            for (JsonNode at : m.path("atUsers")) {
                String staff = at.path("staffId").asText("");
                if (!staff.isEmpty()) {
                    mentioned.add(staff);
                }
            }
            ChannelAddressing.Inbound inbound = new ChannelAddressing.Inbound(EventSource.DINGTALK, chatId, single,
                    sender, mentioned, Set.of());
            ChannelAddressing.Delivery delivery = addressing.address(inbound, staff -> ownerOf(conn, staff));
            if (delivery.toProject()) {
                deliverProject(conn, delivery.projectId(), delivery.projectOwner(), m, data, sender, text, msgId);
                saveMedia(conn, m, msgId, delivery.projectOwner());
                return;
            }
            if (delivery.targets().isEmpty() && single) {
                hint(conn, sender);
                return;
            }
            for (ChannelAddressing.Target target : delivery.targets()) {
                deliver(target.owner(), m, data, sender, text, single, target.fromOwner(), msgId);
            }
            String mediaOwner = senderOwner != null ? senderOwner
                    : delivery.targets().stream().map(ChannelAddressing.Target::owner).findFirst().orElse(null);
            saveMedia(conn, m, msgId, mediaOwner);
        } catch (IOException | RuntimeException e) {
            log.warn("dingtalk message dropped: {}", e.getMessage());
        }
    }

    /** A bound group chat's message goes to its project, as the binder: one copy, no per-member fan-out. */
    private void deliverProject(Connection conn, String projectId, String projectOwner, JsonNode m, String raw,
                                String sender, String text, String msgId) {
        EventSource source = links.find(projectOwner, EventSource.DINGTALK).orElse(null);
        if (source == null || !source.enabled() || !source.linkedTo(conn.clientId)) {
            return;
        }
        String chatId = m.path("conversationId").asText(null);
        long at = m.path("createAt").asLong(0);
        InboxEvent e = new InboxEvent(
                ChannelIds.messageId(EventSource.DINGTALK, msgId, source.owner()),
                source.owner(), EventSource.DINGTALK, msgId, chatId,
                m.path("conversationTitle").asText("群聊"), "group", null,
                sender, m.path("senderNick").asText(null), text, true, raw,
                EventPriority.P2, null, false, null,
                at > 0 ? Instant.ofEpochMilli(at) : Instant.now(), Instant.now(), Instant.now(),
                m.path("msgtype").asText("text"), msgId, "user", mentions(m), null, null, null, projectId);
        inbox.ingest(source, e, false, false);
    }

    /** The file a message carries, when it has one; {@code downloadCode} is exchanged for a URL. */
    record Media(String downloadCode, String name, String mimeType) {
    }

    static Media media(JsonNode m) {
        String code = m.path("content").path("downloadCode").asText(null);
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (m.path("msgtype").asText("")) {
            case "picture" -> new Media(code, "图片.jpg", "image/jpeg");
            case "file" -> new Media(code, m.path("content").path("fileName").asText("文件"),
                    "application/octet-stream");
            case "audio" -> new Media(code, "语音.amr", "audio/amr");
            case "video" -> new Media(code, "视频.mp4", "video/mp4");
            default -> null;
        };
    }

    /** Pulls a message's file into Files once, in the background: the message itself is already stored. */
    private void saveMedia(Connection conn, JsonNode m, String msgId, String owner) {
        if (owner == null) {
            return;
        }
        Media file = media(m);
        if (file == null) {
            return;
        }
        work.execute(() -> TenantContext.run(conn.companyId, () -> {
            try {
                byte[] bytes = download(conn, file.downloadCode());
                mediaService.save(owner, EventSource.DINGTALK, msgId, file.downloadCode(),
                        file.name(), file.mimeType(), bytes);
            } catch (Exception e) {
                log.warn("dingtalk: could not fetch attachment: {}", e.getMessage());
            }
        }));
    }

    private byte[] download(Connection conn, String downloadCode) throws IOException, InterruptedException {
        JsonNode r = post(api + "/v1.0/robot/messageFiles/download", conn.token(),
                JSON.createObjectNode().put("downloadCode", downloadCode).put("robotCode", conn.clientId));
        String url = r.path("downloadUrl").asText(null);
        if (url == null || url.isBlank()) {
            throw new IOException("钉钉没有返回下载地址");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) {
            throw new IOException("下载附件 HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    /** The message's text; other kinds get a short placeholder (their content isn't fetched). */
    static String text(JsonNode m) {
        String type = m.path("msgtype").asText("text");
        return switch (type) {
            case "text" -> m.path("text").path("content").asText("").strip();
            case "richText" -> {
                StringBuilder sb = new StringBuilder();
                m.path("content").path("richText").forEach(p -> sb.append(p.path("text").asText("")));
                yield sb.toString().strip();
            }
            case "picture" -> "[图片]";
            case "audio" -> m.path("content").path("recognition").asText("[语音]");
            case "video" -> "[视频]";
            case "file" -> "[文件] " + m.path("content").path("fileName").asText("");
            default -> "[" + type + "]";
        };
    }

    /**
     * The sender's own copy counts as a message to their SuperAgent even from a group (they @-mentioned the bot to
     * reach it), so it isn't taken for one of their own group remarks and ignored.
     */
    private void deliver(String owner, JsonNode m, String raw, String sender, String text, boolean single,
                         boolean fromOwner, String msgId) {
        EventSource source = links.find(owner, EventSource.DINGTALK).orElse(null);
        if (source == null || !source.enabled()) {
            return;
        }
        String chatId = m.path("conversationId").asText(null);
        long at = m.path("createAt").asLong(0);
        InboxEvent e = new InboxEvent(
                ChannelIds.messageId(EventSource.DINGTALK, msgId, owner),
                owner, EventSource.DINGTALK, msgId, chatId,
                single ? "私聊" : m.path("conversationTitle").asText("群聊") + (fromOwner ? "（@机器人）" : ""),
                single || fromOwner ? "p2p" : "group", null,
                sender, m.path("senderNick").asText(null), text, true, raw,
                EventPriority.P2, null, false, null, at > 0 ? Instant.ofEpochMilli(at) : Instant.now(), Instant.now(), Instant.now(),
                m.path("msgtype").asText("text"), msgId, "user", mentions(m), null, null, null);
        inbox.ingest(source, e, fromOwner, false);
    }

    /** Who a message @-ed, as the channel names them; null when nobody was. */
    static String mentions(JsonNode m) {
        List<String> names = new ArrayList<>();
        for (JsonNode at : m.path("atUsers")) {
            String staff = at.path("staffId").asText("");
            if (!staff.isEmpty()) {
                names.add(staff);
            }
        }
        return names.isEmpty() ? null : String.join(",", names);
    }

    private boolean bind(Connection conn, String userId, String text) {
        ChannelIdentityService.BindResult r =
                identities.bind(EventSource.DINGTALK, conn.companyId, conn.clientId, userId, text);
        switch (r.outcome()) {
            case NOT_A_BIND -> {
                return false;
            }
            case LOCKED -> send(conn, userId, "绑定码错误次数过多，请联系管理员。");
            case BAD_CODE -> send(conn, userId, "绑定码不正确或已失效，请在 SuperAgent 的「连接」页面重新生成。");
            case LINKED -> {
                log.info("dingtalk: {} linked by bind code", r.owner());
                send(conn, userId, "已关联。私聊我或在群里 @我 的消息会交给你的 SuperAgent，紧急的事会私聊提醒你。");
            }
        }
        return true;
    }

    private void hint(Connection conn, String userId) {
        if (!identities.hintAllowed(conn.companyId + "/" + userId, HINT_EVERY)) {
            return;
        }
        send(conn, userId, "你的钉钉账号还没有关联 SuperAgent。请在 SuperAgent 的「连接」页面找到钉钉，按提示把绑定码发给我。");
    }

    /** Called inside the owner's company: sends through that company's app. */
    private void notifyOwner(EventSource source, String text) {
        Connection conn = connection();
        if (conn == null || !source.linkedTo(conn.clientId)) {
            return;
        }
        send(conn, source.ownerExternalId(), text);
    }

    /** A one-to-one message from the app's bot (robotCode is the app's client id for an app bot). */
    private void send(Connection conn, String userId, String text) {
        try {
            sendNow(conn, userId, text);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.warn("dingtalk send failed: {}", e.getMessage());
        }
    }

    private void sendNow(Connection conn, String userId, String text) throws IOException, InterruptedException {
        sendNow(conn, userId, text, ChannelOutboxMessage.TEXT);
    }

    private void sendNow(Connection conn, String userId, String text, String format)
            throws IOException, InterruptedException {
        boolean markdown = ChannelOutboxMessage.MARKDOWN.equalsIgnoreCase(format)
                || ChannelOutboxMessage.CARD.equalsIgnoreCase(format);
        ObjectNode body = JSON.createObjectNode().put("robotCode", conn.clientId)
                .put("msgKey", markdown ? "sampleMarkdown" : "sampleText");
        String param = markdown
                ? JSON.createObjectNode().put("title", firstLine(text)).put("text", text).toString()
                : JSON.createObjectNode().put("content", text).toString();
        body.put("msgParam", param);
        body.putArray("userIds").add(userId);
        post(api + "/v1.0/robot/oToMessages/batchSend", conn.token(), body);
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        return end < 0 ? text : text.substring(0, end);
    }

    @Override
    public void send(ChannelOutboxMessage message) throws ChannelSendException {
        if (ChannelOutboxMessage.EMPLOYEE.equals(message.senderIdentity())) {
            throw new ChannelSendException("钉钉不支持以员工身份发送消息", false);
        }
        if (!message.attachmentIds().isEmpty()) {
            throw new ChannelSendException("钉钉暂不支持出站附件", false);
        }
        Connection conn = connection();
        if (conn == null) {
            throw new ChannelSendException("钉钉 Stream 未建立", true);
        }
        if (lease != null && !lease.owns(EventSource.DINGTALK, conn.leaseVersion)) {
            throw new ChannelSendException("这条连接不在本实例", true);
        }
        EventSource source = links.find(message.owner(), EventSource.DINGTALK).orElse(null);
        if (source == null || !source.enabled()) {
            throw new ChannelSendException("该员工没有启用钉钉", false);
        }
        if (!source.linkedTo(conn.clientId)) {
            throw new ChannelSendException("该员工还没有关联钉钉", false);
        }
        try {
            sendNow(conn, source.ownerExternalId(), message.body(), message.format());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ChannelSendException("发送被中断", true);
        } catch (IOException e) {
            throw new ChannelSendException(e.getMessage(), true);
        }
    }

    // --- helpers ---

    private JsonNode post(String url, String token, JsonNode body) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        if (token != null) {
            b.header("x-acs-dingtalk-access-token", token);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode json = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
        if (r.statusCode() >= 300 || json.path("errcode").asInt(0) != 0) {
            String msg = json.path("message").asText(json.path("errmsg").asText(r.body()));
            throw new IOException("HTTP " + r.statusCode() + " " + msg);
        }
        return json;
    }

    static String mobile(String phone) {
        if (phone == null) {
            return null;
        }
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.startsWith("86") && digits.length() == 13) {
            digits = digits.substring(2);
        }
        return digits.length() >= 6 ? digits : null;
    }

    private static String describe(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (m.contains("40089") || m.toLowerCase().contains("invalid") && m.toLowerCase().contains("app")) {
            return "Client ID 或 Client Secret 不正确：" + m;
        }
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) {
            return "无法连接钉钉开放平台，请检查服务器的网络或代理";
        }
        return m;
    }

    /** Socket callbacks run on the HTTP client's threads, so the company is set here rather than assumed. */
    private void setStatus(String companyId, String status, String error) {
        TenantContext.run(companyId, () -> {
            integrations.setStatus(IntegrationService.DINGTALK, status, error);
            if ("connected".equals(status) && health != null) {
                health.connected(EventSource.DINGTALK);
            }
        });
        if (error != null) {
            log.warn("dingtalk ({}): {}", companyId, error);
        }
    }

    // --- lifecycle ---

    /** Connections open per company as each starts ({@link CompanyStarted}, after this). */
    @Override
    public void start() {
        running = true;
        ticker.scheduleWithFixedDelay(() -> connections.values().forEach(conn -> {
            if (conn.socket == null) {
                return;
            }
            try {
                TenantContext.run(conn.companyId, () -> syncIdentities(conn));
            } catch (RuntimeException e) {
                log.warn("dingtalk: phone matching failed for company {}: {}", conn.companyId, e.getMessage());
            }
        }), 1, 1, TimeUnit.HOURS);
        leaseTicker.scheduleWithFixedDelay(() -> {
            if (companies == null || lease == null) {
                return;
            }
            companies.forEach(() -> {
                try {
                    maintainLease();
                } catch (RuntimeException e) {
                    log.warn("dingtalk: lease pass failed: {}", e.getMessage());
                }
            });
        }, 30, 30, TimeUnit.SECONDS);
    }

    /** Renews the connection's lease, or takes it when this instance has no connection yet. */
    private void maintainLease() {
        String companyId = TenantContext.require();
        if (!integrations.ready(IntegrationService.DINGTALK) || !modes.longConnection(EventSource.DINGTALK)) {
            return;
        }
        if (connections.containsKey(companyId)) {
            if (!lease.renew(EventSource.DINGTALK)) {
                reconnect(); // lost the lease: stop receiving on a connection we no longer own
            }
        } else if (lease.acquire(EventSource.DINGTALK) > 0) {
            reconnect();
        }
    }

    @Override
    public void stop() {
        running = false;
        connections.keySet().forEach(id -> disconnect(connections.remove(id)));
        ticker.shutdownNow();
        leaseTicker.shutdownNow();
        work.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
