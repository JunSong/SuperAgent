package com.superagent.event.feishu;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lark.oapi.Client;
import com.lark.oapi.core.request.EventReq;
import com.lark.oapi.core.response.EventResp;
import com.lark.oapi.core.response.RawResponse;
import com.lark.oapi.core.token.AccessTokenType;
import com.lark.oapi.core.utils.Jsons;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.contact.v3.model.GetUserReq;
import com.lark.oapi.service.contact.v3.model.GetUserResp;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateFileReq;
import com.lark.oapi.service.im.v1.model.CreateFileReqBody;
import com.lark.oapi.service.im.v1.model.CreateFileResp;
import com.lark.oapi.service.im.v1.model.CreateImageReq;
import com.lark.oapi.service.im.v1.model.CreateImageReqBody;
import com.lark.oapi.service.im.v1.model.CreateImageResp;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.GetChatReq;
import com.lark.oapi.service.im.v1.model.GetChatResp;
import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.P2MessageRecalledV1;
import com.lark.oapi.service.im.v1.model.P2MessageReadV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import com.superagent.core.inbox.EventPriority;
import com.superagent.core.integration.IntegrationChanged;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.tenant.CompanyStarted;
import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelSendException;
import com.superagent.core.channel.ChannelSender;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserStore;
import com.superagent.files.FileService;
import com.superagent.event.InboxService;
import com.superagent.event.channel.ChannelCapabilities;
import com.superagent.event.channel.ChannelAddressing;
import com.superagent.event.channel.ChannelConnector;
import com.superagent.event.channel.ChannelIdentityService;
import com.superagent.event.channel.ChannelIds;
import com.superagent.event.channel.ChannelLeaseService;
import com.superagent.event.channel.ChannelMediaService;
import com.superagent.event.channel.ChannelWebhook;
import com.superagent.event.channel.EmployeeIdentityService;
import com.superagent.platform.integration.ChannelModeService;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.tenant.CompanyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The company's Feishu app (set up under System Settings → integrations), connected over Feishu's long connection (the server dials out, so no public
 * callback URL is needed). One app serves everyone: each received message goes to the inbox of the employees
 * it concerns, and SuperAgent's alerts go back to each employee's own Feishu DM. The handler returns at once
 * because Feishu redelivers events not acknowledged within seconds.
 *
 * <p>Who is who: employees are matched to their Feishu account by phone number (contact API, on connect and
 * hourly); anyone it can't match DMs the bot "绑定 &lt;code&gt;" with the code shown on the Connectors page.
 * Its connection state is reported to {@link IntegrationService}, which shows it to administrators.
 *
 * <p>Each company has its own app and so its own connection, kept by company (two companies may even use the same
 * app id). Everything a connection does — receiving, matching, sending — runs as its company.
 * Routing: a DM to the bot belongs to its sender; a group message goes to every linked member of the chat
 * (triage decides how much it matters to each of them).
 */
@Component
public class FeishuConnector implements SmartLifecycle, ChannelConnector, ChannelSender, ChannelWebhook {

    private static final Logger log = LoggerFactory.getLogger(FeishuConnector.class);
    private static final int PHONE_BATCH = 50;
    private static final Duration MEMBERS_TTL = Duration.ofMinutes(10);
    private static final Duration HINT_EVERY = Duration.ofHours(6);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final IntegrationService integrations;
    private final ChannelModeService modes;
    private final EventSourceStore links;
    private final ChannelIdentityService identities;
    private final UserStore users;
    private final InboxService inbox;
    private final ChannelMediaService media;
    private final ChannelAddressing addressing;
    private com.superagent.event.channel.ChannelHealthService health; // null in tests
    private ChannelLeaseService lease; // null in tests and on a single instance
    private CompanyService companies; // for the lease retry pass; null in tests
    private EmployeeIdentityService employeeIdentities; // null in tests
    private FileService files; // null in tests: no outbound attachments
    private com.superagent.event.channel.ChannelReceiptService receipts; // null in tests: reads aren't recorded
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService leaseTicker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "feishu-lease");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService work = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "feishu-inbox");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "feishu-sync");
        t.setDaemon(true);
        return t;
    });
    /** companyId → that company's live connection. */
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    /** Company id → a client-only connection for webhook pushes (no long connection). */
    private final Map<String, Connection> webhookConnections = new ConcurrentHashMap<>();
    private final Map<String, Object> reconnecting = new ConcurrentHashMap<>();
    private volatile boolean running;

    /** A company's live app: the API client, the long connection, and lookups cached for its lifetime. */
    private static final class Connection {
        final String companyId;
        final String appId;
        final Client api;
        volatile long leaseVersion; // fencing version this connection was opened with
        volatile com.lark.oapi.ws.Client ws;
        final Map<String, String> names = new ConcurrentHashMap<>();
        final Map<String, String> chats = new ConcurrentHashMap<>();
        final Map<String, Members> members = new ConcurrentHashMap<>();

        Connection(String companyId, String appId, Client api) {
            this.companyId = companyId;
            this.appId = appId;
            this.api = api;
        }
    }

    private record Members(Set<String> openIds, Instant fetchedAt) {
    }

    public FeishuConnector(IntegrationService integrations, ChannelModeService modes, EventSourceStore links,
                           ChannelIdentityService identities, UserStore users, InboxService inbox,
                           ChannelMediaService media, ChannelAddressing addressing) {
        this.integrations = integrations;
        this.modes = modes;
        this.links = links;
        this.identities = identities;
        this.users = users;
        this.inbox = inbox;
        this.media = media;
        this.addressing = addressing;
        inbox.registerNotifier(EventSource.FEISHU, this::notifyOwner);
    }

    @Override
    public String type() {
        return EventSource.FEISHU;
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
    void setReceipts(com.superagent.event.channel.ChannelReceiptService receipts) {
        this.receipts = receipts;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCompanies(CompanyService companies) {
        this.companies = companies;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEmployeeIdentities(EmployeeIdentityService employeeIdentities) {
        this.employeeIdentities = employeeIdentities;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFiles(FileService files) {
        this.files = files;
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
        if (IntegrationService.FEISHU.equals(changed.key()) && running && TenantContext.current().isPresent()) {
            webhookConnections.remove(TenantContext.require());
            work.execute(TenantContext.wrap(this::reconnect));
        }
    }

    /** The current company's connection: closes the old one and opens one if its app is set up. */
    private void reconnect() {
        String companyId = TenantContext.require();
        synchronized (reconnecting.computeIfAbsent(companyId, k -> new Object())) {
            disconnect(connections.remove(companyId));
            if (!modes.longConnection(EventSource.FEISHU)) {
                setStatus("webhook", null); // events arrive on the callback URL instead
                return;
            }
            long leaseVersion = 0;
            if (lease != null) {
                leaseVersion = lease.acquire(EventSource.FEISHU);
                if (leaseVersion == 0) {
                    setStatus("connecting", "另一个实例持有这条连接");
                    return;
                }
            }
            if (integrations.ready(IntegrationService.FEISHU)) {
                connect(companyId, leaseVersion);
            }
        }
    }

    /** Verifies the credentials (fetching the bot's own id), then opens the long connection on its own thread. */
    private void connect(String companyId, long leaseVersion) {
        String appId = integrations.value(IntegrationService.FEISHU, "appId").orElse(null);
        String secret = integrations.value(IntegrationService.FEISHU, "appSecret").orElse(null);
        if (appId == null || secret == null) {
            setStatus("error", "App Secret 无法读取，请在系统设置里重新填写");
            return;
        }
        setStatus("connecting", null);
        // Bounded, so an unreachable Feishu shows up as an error instead of a check that never returns.
        // Lark is the same platform under another domain: the app was made on one of them.
        com.lark.oapi.core.enums.BaseUrlEnum base = IntegrationService.FEISHU_DOMAIN_LARK.equals(
                integrations.value(IntegrationService.FEISHU, "domain").orElse(null))
                ? com.lark.oapi.core.enums.BaseUrlEnum.LarkSuite : com.lark.oapi.core.enums.BaseUrlEnum.FeiShu;
        Client api = Client.newBuilder(appId, secret).openBaseUrl(base).requestTimeout(15, TimeUnit.SECONDS).build();
        String botOpenId;
        try {
            botOpenId = botOpenId(api);
        } catch (Exception e) {
            setStatus("error", describe(e));
            return;
        }
        Connection conn = new Connection(companyId, appId, api);
        conn.leaseVersion = leaseVersion;
        EventDispatcher dispatcher = dispatcher(conn, "", "");
        conn.ws = new com.lark.oapi.ws.Client.Builder(appId, secret).domain(base.getUrl())
                .eventHandler(dispatcher).autoReconnect(true).build();
        connections.put(companyId, conn);
        Thread t = new Thread(() -> TenantContext.run(conn.companyId, () -> {
            try {
                conn.ws.start(); // connects (retrying itself on failure), then pings on its own executor
                if (live(conn)) {
                    setStatus("connected", null);
                    log.info("feishu app {} connected for company {} (bot {})", appId, conn.companyId, botOpenId);
                    syncIdentities(conn);
                }
            } catch (RuntimeException e) {
                setStatus("error", "长连接启动失败：" + e.getMessage());
            }
        }), "feishu-ws");
        t.setDaemon(true);
        t.start();
    }

    /** GET /bot/v3/info: the bot's own open_id, for the log; doubles as a credentials check. */
    private static String botOpenId(Client api) throws Exception {
        JsonNode body = call(api.get("/open-apis/bot/v3/info", null, AccessTokenType.Tenant));
        return body.path("bot").path("open_id").asText(null);
    }

    // --- who is who ---

    /**
     * Links every employee with a phone number to their Feishu account, by asking the contact API who has that
     * number. Someone already linked under this app keeps their link (it may have come from a bind code).
     */
    void syncIdentities(Connection conn) {
        Map<String, User> byMobile = new LinkedHashMap<>();
        for (User u : users.listUsers()) {
            String mobile = mobile(u.phone());
            if (u.enabled() && mobile != null) {
                byMobile.put(mobile, u);
            }
        }
        List<String> mobiles = new ArrayList<>(byMobile.keySet());
        int linked = 0;
        for (int i = 0; i < mobiles.size(); i += PHONE_BATCH) {
            List<String> chunk = mobiles.subList(i, Math.min(mobiles.size(), i + PHONE_BATCH));
            JsonNode found;
            try {
                ObjectNode req = JSON.createObjectNode();
                chunk.forEach(req.putArray("mobiles")::add);
                req.put("include_resigned", false);
                found = call(conn.api.post("/open-apis/contact/v3/users/batch_get_id?user_id_type=open_id", req,
                        AccessTokenType.Tenant));
            } catch (Exception e) {
                log.warn("feishu: can't match employees by phone (does the app have the contact permission?): {}",
                        e.getMessage());
                return;
            }
            for (JsonNode hit : found.path("user_list")) {
                User u = byMobile.get(mobile(hit.path("mobile").asText(null)));
                String openId = hit.path("user_id").asText("");
                if (u != null && !openId.isEmpty()
                        && identities.link(EventSource.FEISHU, conn.appId, u.id(), openId, false)) {
                    linked++;
                }
            }
        }
        Set<String> active = new HashSet<>();
        for (User u : users.listUsers()) {
            if (u.enabled()) {
                active.add(u.id());
            }
        }
        int cleared = identities.prune(EventSource.FEISHU, conn.appId, active);
        if (linked > 0) {
            log.info("feishu: linked {} employees by phone", linked);
        }
        if (cleared > 0) {
            log.info("feishu: unlinked {} employees who are disabled or gone", cleared);
        }
    }

    /** open_id → username for everyone linked under this app. */
    private Map<String, String> owners(Connection conn) {
        return identities.owners(EventSource.FEISHU, conn.appId);
    }

    // --- receiving ---

    private void receive(Connection conn, P2MessageReceiveV1 event) {
        try {
            if (!live(conn) || event.getEvent() == null) {
                return;
            }
            EventMessage m = event.getEvent().getMessage();
            EventSender sender = event.getEvent().getSender();
            String senderOpenId = sender != null && sender.getSenderId() != null ? sender.getSenderId().getOpenId() : null;
            boolean fromBot = sender != null && "app".equals(sender.getSenderType());

            Map<String, String> mentionNames = new LinkedHashMap<>();
            Set<String> mentioned = new HashSet<>();
            if (m.getMentions() != null) {
                for (MentionEvent mention : m.getMentions()) {
                    mentionNames.put(mention.getKey(), mention.getName());
                    if (mention.getId() != null && mention.getId().getOpenId() != null) {
                        mentioned.add(mention.getId().getOpenId());
                    }
                }
            }
            String text = FeishuMessages.text(m.getMessageType(), m.getContent(), mentionNames);
            String mentions = mentionNames.isEmpty() ? null : String.join(",", mentionNames.values());
            String raw = Jsons.DEFAULT.toJson(event);
            Map<String, String> owners = owners(conn);

            boolean direct = "p2p".equals(m.getChatType());
            if (direct && (senderOpenId == null || bind(conn, senderOpenId, text))) {
                return;
            }
            ChannelAddressing.Inbound inbound = new ChannelAddressing.Inbound(EventSource.FEISHU, m.getChatId(), direct,
                    senderOpenId, mentioned, direct ? Set.of() : members(conn, m.getChatId()));
            ChannelAddressing.Delivery delivery = addressing.address(inbound,
                    id -> Optional.ofNullable(owners.get(id)));
            if (direct && delivery.targets().isEmpty()) {
                hint(conn, senderOpenId);
                return;
            }
            if (delivery.toProject()) {
                deliverProject(conn, delivery.projectId(), delivery.projectOwner(), m, raw, senderOpenId, text,
                        mentions, fromBot);
                saveMedia(conn, m, delivery.projectOwner());
                return;
            }
            for (ChannelAddressing.Target target : delivery.targets()) {
                deliver(conn, target.owner(), m, raw, senderOpenId, text, mentions,
                        target.mentionsMe(), target.fromOwner(), fromBot);
            }
            String mediaOwner = owners.get(senderOpenId);
            if (mediaOwner == null && !delivery.targets().isEmpty()) {
                mediaOwner = delivery.targets().get(0).owner();
            }
            saveMedia(conn, m, mediaOwner);
        } catch (RuntimeException e) {
            log.warn("feishu message dropped: {}", e.getMessage());
        }
    }

    private void deliver(Connection conn, String owner, EventMessage m, String raw, String senderOpenId, String text,
                         String mentions, boolean mentionsOwner, boolean fromOwner, boolean fromBot) {
        EventSource source = links.find(owner, EventSource.FEISHU).orElse(null);
        if (source == null || !source.enabled()) {
            return;
        }
        boolean direct = "p2p".equals(m.getChatType());
        InboxEvent e = new InboxEvent(
                ChannelIds.messageId(EventSource.FEISHU, m.getMessageId(), owner),
                owner, EventSource.FEISHU, m.getMessageId(), m.getChatId(),
                direct ? "私聊" : chatName(conn, m.getChatId()), m.getChatType(),
                m.getThreadId() != null ? m.getThreadId() : m.getRootId(),
                senderOpenId, userName(conn, senderOpenId), text, direct || mentionsOwner, raw,
                EventPriority.P2, null, false, null, millis(m.getCreateTime()), Instant.now(), Instant.now(),
                m.getMessageType(), m.getMessageId(), fromBot ? "bot" : "user", mentions,
                m.getParentId(), null, null);
        inbox.ingest(source, e, fromOwner, fromBot);
    }

    /** A bound group chat's message goes to its project, as the binder: one copy, no per-member fan-out. */
    private void deliverProject(Connection conn, String projectId, String projectOwner, EventMessage m, String raw,
                                String senderOpenId, String text, String mentions, boolean fromBot) {
        EventSource source = links.find(projectOwner, EventSource.FEISHU).orElse(null);
        if (source == null || !source.enabled() || !source.linkedTo(conn.appId)) {
            return;
        }
        InboxEvent e = new InboxEvent(
                ChannelIds.messageId(EventSource.FEISHU, m.getMessageId(), source.owner()),
                source.owner(), EventSource.FEISHU, m.getMessageId(), m.getChatId(), chatName(conn, m.getChatId()),
                m.getChatType(), m.getThreadId() != null ? m.getThreadId() : m.getRootId(),
                senderOpenId, userName(conn, senderOpenId), text, false, raw,
                EventPriority.P2, null, false, null, millis(m.getCreateTime()), Instant.now(), Instant.now(),
                m.getMessageType(), m.getMessageId(), fromBot ? "bot" : "user", mentions, m.getParentId(), null, null,
                projectId);
        inbox.ingest(source, e, false, fromBot);
    }

    /** Pulls a message's file into Files once, in the background: the message itself is already stored. */
    private void saveMedia(Connection conn, EventMessage m, String owner) {
        if (owner == null) {
            return;
        }
        FeishuMessages.Media file = FeishuMessages.media(m.getMessageType(), m.getContent());
        if (file == null || file.key() == null) {
            return;
        }
        work.execute(() -> TenantContext.run(conn.companyId, () -> {
            try {
                RawResponse resp = conn.api.get("/open-apis/im/v1/messages/" + m.getMessageId()
                                + "/resources/" + file.key() + "?type=" + file.type(), null, AccessTokenType.Tenant);
                if (resp.getStatusCode() != 200 || resp.getBody() == null) {
                    throw new IllegalStateException("HTTP " + resp.getStatusCode());
                }
                media.save(owner, EventSource.FEISHU, m.getMessageId(), file.key(),
                        file.name(), file.mimeType(), resp.getBody());
            } catch (Exception e) {
                log.warn("feishu: could not fetch attachment {}: {}", file.key(), e.getMessage());
            }
        }));
    }

    /** The sender recalled a message: every inbox copy stays, marked recalled (the raw is kept too). */
    private void recalled(P2MessageRecalledV1 event) {
        String messageId = event.getEvent() == null ? null : event.getEvent().getMessageId();
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        long millis = 0;
        try {
            millis = Long.parseLong(event.getEvent().getRecallTime() == null
                    ? "" : event.getEvent().getRecallTime().strip());
        } catch (NumberFormatException ignored) {
            // the event carries no usable time; mark it as recalled now
        }
        inbox.markRecalled(EventSource.FEISHU, messageId, millis > 0 ? Instant.ofEpochMilli(millis) : Instant.now());
    }

    /** "绑定 XXXX" with the code from the Connectors page: links the sender's Feishu account to that employee. */
    private boolean bind(Connection conn, String senderOpenId, String text) {
        ChannelIdentityService.BindResult r =
                identities.bind(EventSource.FEISHU, conn.companyId, conn.appId, senderOpenId, text);
        switch (r.outcome()) {
            case NOT_A_BIND -> {
                return false;
            }
            case LOCKED -> send(conn, senderOpenId, "绑定码错误次数过多，请联系管理员。");
            case BAD_CODE -> send(conn, senderOpenId, "绑定码不正确或已失效，请在 SuperAgent 的「连接」页面重新生成。");
            case LINKED -> {
                log.info("feishu: {} linked by bind code", r.owner());
                send(conn, senderOpenId, "已关联。发给我的消息和群里与你有关的消息会交给你的 SuperAgent，紧急的事会私聊提醒你。");
            }
        }
        return true;
    }

    /** Someone the app doesn't know DMed the bot: tell them how to link, now and then. */
    private void hint(Connection conn, String openId) {
        if (!identities.hintAllowed(conn.companyId + "/" + openId, HINT_EVERY)) {
            return;
        }
        send(conn, openId, "你的飞书账号还没有关联 SuperAgent。请在 SuperAgent 的「连接」页面找到飞书，按提示把绑定码发给我。");
    }

    /** Pushes a short alert to an employee's Feishu DM (needs them linked under their company's current app). */
    private void notifyOwner(EventSource source, String text) {
        Connection conn = connections.get(TenantContext.require());
        if (conn == null || !source.linkedTo(conn.appId)) {
            return;
        }
        send(conn, source.ownerExternalId(), text);
    }

    private void send(Connection conn, String openId, String text) {
        try {
            sendNow(conn, openId, text);
        } catch (Exception e) {
            log.warn("feishu send failed: {}", e.getMessage());
        }
    }

    private void sendNow(Connection conn, String openId, String text) throws Exception {
        sendNow(conn, openId, text, ChannelOutboxMessage.TEXT);
    }

    private String sendNow(Connection conn, String openId, String text, String format) throws Exception {
        return sendNow(conn, openId, text, format, null);
    }

    /** With a destination (the message being answered), the reply lands under it; otherwise it is a new message. */
    private String sendNow(Connection conn, String openId, String text, String format, String destination)
            throws Exception {
        if (ChannelOutboxMessage.MARKDOWN.equalsIgnoreCase(format)
                || ChannelOutboxMessage.CARD.equalsIgnoreCase(format)) {
            return sendContent(conn, openId, "interactive",
                    card(text, ChannelOutboxMessage.CARD.equalsIgnoreCase(format)), destination);
        }
        return sendContent(conn, openId, "text", JSON.createObjectNode().put("text", text).toString(), destination);
    }

    /** A card: the first line is the title, the body renders as lark_md. */
    static String card(String body, boolean withHeader) {
        String text = body == null ? "" : body;
        ObjectNode card = JSON.createObjectNode();
        card.putObject("config").put("wide_screen_mode", true);
        if (withHeader) {
            card.putObject("header").put("template", "blue")
                    .putObject("title").put("tag", "plain_text").put("content", firstLine(text));
        }
        card.putArray("elements").addObject().put("tag", "div")
                .putObject("text").put("tag", "lark_md").put("content", text);
        return card.toString();
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        String line = end < 0 ? text : text.substring(0, end);
        return line.isBlank() ? "SuperAgent" : line.strip();
    }

    private String sendContent(Connection conn, String openId, String msgType, String content) throws Exception {
        return sendContent(conn, openId, msgType, content, null);
    }

    /** Answering a message (destination = its message id) replies under it; no destination sends a new message. */
    private String sendContent(Connection conn, String openId, String msgType, String content, String destination)
            throws Exception {
        if (destination != null && !destination.isBlank()) {
            ReplyMessageResp resp = conn.api.im().message().reply(ReplyMessageReq.newBuilder()
                    .messageId(destination)
                    .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                            .msgType(msgType).content(content).build())
                    .build());
            if (!resp.success()) {
                throw new IllegalStateException("飞书回复失败：" + resp.getCode() + " " + resp.getMsg());
            }
            return resp.getData() == null ? null : resp.getData().getMessageId();
        }
        CreateMessageResp resp = conn.api.im().message().create(CreateMessageReq.newBuilder()
                .receiveIdType("open_id")
                .createMessageReqBody(CreateMessageReqBody.newBuilder()
                        .receiveId(openId).msgType(msgType).content(content).build())
                .build());
        if (!resp.success()) {
            throw new IllegalStateException("飞书发送失败：" + resp.getCode() + " " + resp.getMsg());
        }
        return resp.getData() == null ? null : resp.getData().getMessageId();
    }

    /** One Files file: images go as an image message, everything else as a file message. */
    private void sendAttachment(Connection conn, String owner, String openId, String fileId) throws Exception {
        if (files == null) {
            throw new IllegalStateException("附件服务不可用");
        }
        FileService.Content content = files.content(fileId, owner);
        Path temp = java.nio.file.Files.createTempFile("feishu-", suffix(content.name()));
        try {
            try (InputStream in = content.resource().getInputStream()) {
                java.nio.file.Files.copy(in, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (content.mimeType() != null && content.mimeType().startsWith("image/")) {
                CreateImageResp resp = conn.api.im().image().create(CreateImageReq.newBuilder()
                        .createImageReqBody(CreateImageReqBody.newBuilder()
                                .imageType("message").image(temp.toFile()).build()).build());
                if (!resp.success() || resp.getData() == null) {
                    throw new IllegalStateException("飞书图片上传失败：" + resp.getCode() + " " + resp.getMsg());
                }
                sendContent(conn, openId, "image",
                        JSON.createObjectNode().put("image_key", resp.getData().getImageKey()).toString());
            } else {
                CreateFileResp resp = conn.api.im().file().create(CreateFileReq.newBuilder()
                        .createFileReqBody(CreateFileReqBody.newBuilder()
                                .fileType("stream").fileName(content.name()).file(temp.toFile()).build()).build());
                if (!resp.success() || resp.getData() == null) {
                    throw new IllegalStateException("飞书文件上传失败：" + resp.getCode() + " " + resp.getMsg());
                }
                sendContent(conn, openId, "file",
                        JSON.createObjectNode().put("file_key", resp.getData().getFileKey()).toString());
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temp);
        }
    }

    private static String suffix(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? ".bin" : name.substring(dot);
    }

    @Override
    public void send(ChannelOutboxMessage message) throws ChannelSendException {
        sendForId(message);
    }

    /** Sends and returns the id Feishu gave the posted body message, so a later read event can be traced to it. */
    @Override
    public String sendForId(ChannelOutboxMessage message) throws ChannelSendException {
        if (ChannelOutboxMessage.EMPLOYEE.equals(message.senderIdentity())) {
            if (!message.attachmentIds().isEmpty()) {
                throw new ChannelSendException("员工身份暂不支持附件", false);
            }
            sendAsEmployee(message);
            return null;
        }
        Connection conn = connections.get(TenantContext.require());
        if (conn == null) {
            throw new ChannelSendException("飞书长连接未建立", true);
        }
        if (lease != null && !lease.owns(EventSource.FEISHU, conn.leaseVersion)) {
            throw new ChannelSendException("这条连接不在本实例", true);
        }
        EventSource source = links.find(message.owner(), EventSource.FEISHU).orElse(null);
        if (source == null || !source.enabled()) {
            throw new ChannelSendException("该员工没有启用飞书", false);
        }
        if (!source.linkedTo(conn.appId)) {
            throw new ChannelSendException("该员工还没有关联飞书", false);
        }
        try {
            String messageId = null;
            if (!message.body().isBlank()) {
                messageId = sendNow(conn, source.ownerExternalId(), message.body(), message.format(),
                        message.destination());
            }
            for (String fileId : message.attachmentIds()) {
                sendAttachment(conn, message.owner(), source.ownerExternalId(), fileId);
            }
            return messageId;
        } catch (Exception e) {
            throw new ChannelSendException(e.getMessage(), true);
        }
    }

    /** The same handlers for a long connection and for webhook pushes; the verification token is set by the latter. */
    private EventDispatcher dispatcher(Connection conn, String token, String encryptKey) {
        return EventDispatcher.newBuilder(token == null ? "" : token, encryptKey == null ? "" : encryptKey)
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) {
                        work.execute(() -> TenantContext.run(conn.companyId, () -> receive(conn, event)));
                    }
                })
                .onP2MessageRecalledV1(new ImService.P2MessageRecalledV1Handler() {
                    @Override
                    public void handle(P2MessageRecalledV1 event) {
                        work.execute(() -> TenantContext.run(conn.companyId, () -> recalled(event)));
                    }
                })
                .onP2MessageReadV1(new ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(P2MessageReadV1 event) {
                        if (receipts == null || event.getEvent() == null) {
                            return;
                        }
                        String[] ids = event.getEvent().getMessageIdList();
                        if (ids == null || ids.length == 0) {
                            return;
                        }
                        java.util.List<String> read = java.util.Arrays.asList(ids);
                        work.execute(() -> TenantContext.run(conn.companyId,
                                () -> receipts.read(EventSource.FEISHU, read)));
                    }
                })
                .build();
    }

    @Override
    public String verify(String companyId, Map<String, String> query) {
        return null; // Feishu verifies its URL with the same POST the dispatcher answers
    }

    @Override
    public String receive(String companyId, Map<String, String> query, String body) {
        return receive(companyId, query, Map.of(), body);
    }

    /**
     * A webhook push: the SDK checks the signature / decrypts with the app's Encrypt Key, answers a URL check, and
     * dispatches the event to the same handler the long connection uses.
     */
    @Override
    public String receive(String companyId, Map<String, String> query, Map<String, String> headers, String body) {
        return TenantContext.call(companyId, () -> {
            if (!integrations.ready(IntegrationService.FEISHU)
                    || modes.longConnection(EventSource.FEISHU)) {
                return "";
            }
            String token = integrations.value(IntegrationService.FEISHU, "verificationToken").orElse(null);
            if (token == null) {
                return ""; // webhook mode has to verify the sender
            }
            try {
                Connection conn = webhookConnection(companyId);
                EventDispatcher dispatcher = dispatcher(conn, token,
                        integrations.value(IntegrationService.FEISHU, "encryptKey").orElse(null));
                EventResp response = dispatcher.handle(request(headers, body));
                if (response == null || response.getBody() == null) {
                    return "";
                }
                return new String(response.getBody(), StandardCharsets.UTF_8);
            } catch (Throwable e) {
                log.warn("feishu webhook: {}", e.getMessage());
                return "";
            }
        });
    }

    private Connection webhookConnection(String companyId) {
        return webhookConnections.computeIfAbsent(companyId, id -> {
            String appId = integrations.value(IntegrationService.FEISHU, "appId").orElse("");
            String secret = integrations.value(IntegrationService.FEISHU, "appSecret").orElse("");
            com.lark.oapi.core.enums.BaseUrlEnum base = IntegrationService.FEISHU_DOMAIN_LARK.equals(
                    integrations.value(IntegrationService.FEISHU, "domain").orElse(null))
                    ? com.lark.oapi.core.enums.BaseUrlEnum.LarkSuite : com.lark.oapi.core.enums.BaseUrlEnum.FeiShu;
            Client api = Client.newBuilder(appId, secret).openBaseUrl(base)
                    .requestTimeout(15, TimeUnit.SECONDS).build();
            return new Connection(id, appId, api);
        });
    }

    private static EventReq request(Map<String, String> headers, String body) {
        EventReq req = new EventReq();
        req.setBody(body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8));
        Map<String, List<String>> all = new HashMap<>();
        headers.forEach((name, value) -> all.put(name, List.of(value)));
        req.setHeaders(all);
        return req;
    }

    // --- lookups (cached per connection) ---

    /** A chat's members' open_ids; needs the chat-member permission, so a failure means "mentions only". */
    private Set<String> members(Connection conn, String chatId) {
        if (chatId == null) {
            return Set.of();
        }
        Members cached = conn.members.get(chatId);
        if (cached != null && Instant.now().isBefore(cached.fetchedAt().plus(MEMBERS_TTL))) {
            return cached.openIds();
        }
        Set<String> ids = new HashSet<>();
        String page = null;
        try {
            for (int i = 0; i < 20; i++) {
                String path = "/open-apis/im/v1/chats/" + chatId + "/members?member_id_type=open_id&page_size=100"
                        + (page == null ? "" : "&page_token=" + page);
                JsonNode data = call(conn.api.get(path, null, AccessTokenType.Tenant));
                data.path("items").forEach(it -> ids.add(it.path("member_id").asText()));
                page = data.path("has_more").asBoolean(false) ? data.path("page_token").asText(null) : null;
                if (page == null) {
                    break;
                }
            }
        } catch (Exception e) {
            log.debug("feishu: members of {} unavailable: {}", chatId, e.getMessage());
        }
        conn.members.put(chatId, new Members(Set.copyOf(ids), Instant.now()));
        return ids;
    }

    /**
     * Display name via the contact API; needs a contact permission, so a failure falls back to the id. Only found
     * names are kept: one granted later shows up without reconnecting.
     */
    private static String userName(Connection conn, String openId) {
        if (openId == null) {
            return null;
        }
        String name = conn.names.computeIfAbsent(openId, id -> {
            try {
                GetUserResp resp = conn.api.contact().v3().user().get(GetUserReq.newBuilder()
                        .userId(id).userIdType("open_id").build());
                if (resp.success() && resp.getData() != null && resp.getData().getUser() != null
                        && resp.getData().getUser().getName() != null) {
                    return resp.getData().getUser().getName();
                }
            } catch (Exception ignored) {
                // permission missing or transient error: show the id this time
            }
            return null;
        });
        return name != null ? name : openId;
    }

    private static String chatName(Connection conn, String chatId) {
        if (chatId == null) {
            return null;
        }
        return conn.chats.computeIfAbsent(chatId, id -> {
            try {
                GetChatResp resp = conn.api.im().v1().chat().get(GetChatReq.newBuilder().chatId(id).build());
                if (resp.success() && resp.getData() != null && resp.getData().getName() != null) {
                    return resp.getData().getName();
                }
            } catch (Exception ignored) {
                // fall back to the id
            }
            return id;
        });
    }

    /** A Feishu open-API reply's {@code data}, or an exception carrying its error message. */
    private static JsonNode call(RawResponse resp) throws Exception {
        JsonNode body = JSON.readTree(new String(resp.getBody(), StandardCharsets.UTF_8));
        if (body.path("code").asInt(-1) != 0) {
            throw new IllegalStateException(body.path("msg").asText("HTTP " + resp.getStatusCode()));
        }
        return body.has("data") ? body.path("data") : body;
    }

    /** Digits (and a leading +) only, so "138 0000-0000" and "13800000000" are the same number. */
    static String mobile(String phone) {
        if (phone == null) {
            return null;
        }
        String s = phone.strip().replaceAll("[\\s()-]", "");
        return s.matches("\\+?\\d{5,20}") ? s : null;
    }

    private boolean live(Connection conn) {
        return connections.get(conn.companyId) == conn;
    }

    /** Uses the employee's own user token: Feishu's message API accepts it for a user-authorized app. */
    private void sendAsEmployee(ChannelOutboxMessage message) throws ChannelSendException {
        String token = employeeIdentities == null ? null
                : employeeIdentities.token(message.owner(), EventSource.FEISHU).orElse(null);
        if (token == null) {
            throw new ChannelSendException("该员工还没有授权飞书身份", false);
        }
        EventSource source = links.find(message.owner(), EventSource.FEISHU).orElse(null);
        if (source == null || source.ownerExternalId() == null) {
            throw new ChannelSendException("该员工还没有关联飞书", false);
        }
        boolean lark = IntegrationService.FEISHU_DOMAIN_LARK.equals(
                integrations.value(IntegrationService.FEISHU, "domain").orElse(null));
        String base = lark ? "https://open.larksuite.com" : "https://open.feishu.cn";
        String body = JSON.createObjectNode()
                .put("receive_id", source.ownerExternalId())
                .put("msg_type", "text")
                .put("content", JSON.createObjectNode().put("text", message.body()).toString())
                .toString();
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(base + "/open-apis/im/v1/messages?receive_id_type=open_id"))
                    .timeout(java.time.Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode answer = JSON.readTree(response.body() == null ? "{}" : response.body());
            if (response.statusCode() >= 300 || answer.path("code").asInt(-1) != 0) {
                throw new ChannelSendException("飞书员工身份发送失败："
                        + answer.path("msg").asText("HTTP " + response.statusCode()), true);
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ChannelSendException("飞书员工身份发送失败：" + e.getMessage(), true);
        }
    }

    /** For the current company (every caller runs as the connection's company). */
    private void setStatus(String status, String error) {
        integrations.setStatus(IntegrationService.FEISHU, status, error);
        if ("connected".equals(status) && health != null) {
            health.connected(EventSource.FEISHU);
        }
        if (error != null) {
            log.warn("feishu ({}): {}", TenantContext.require(), error);
        }
    }

    /**
     * The SDK's long-connection client has no public close: turn off its auto-reconnect and call its
     * protected disconnect, then stop its ping executor, so an old connection doesn't linger after the
     * administrator changes or disables the app.
     */
    private void disconnect(Connection conn) {
        if (conn == null || conn.ws == null) {
            return;
        }
        try {
            Field auto = com.lark.oapi.ws.Client.class.getDeclaredField("autoReconnect");
            auto.setAccessible(true);
            auto.set(conn.ws, Boolean.FALSE);
            Method close = com.lark.oapi.ws.Client.class.getDeclaredMethod("disconnect");
            close.setAccessible(true);
            close.invoke(conn.ws);
            Field executor = com.lark.oapi.ws.Client.class.getDeclaredField("executor");
            executor.setAccessible(true);
            ((ExecutorService) executor.get(conn.ws)).shutdownNow();
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warn("feishu: could not close the old connection cleanly: {}", e.getMessage());
        }
    }

    /** Tells "the server can't reach Feishu" apart from "Feishu rejected the credentials". */
    private static String describe(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException
                    || t instanceof java.net.SocketTimeoutException || t instanceof java.io.InterruptedIOException) {
                return "无法连接飞书 / Lark 开放平台，请检查服务器的网络或代理，以及「版本」是否选对";
            }
        }
        return "飞书拒绝了连接（请检查 App ID / App Secret 和应用权限）：" + e.getMessage();
    }

    private static Instant millis(String ms) {
        try {
            return ms == null ? null : Instant.ofEpochMilli(Long.parseLong(ms));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // --- lifecycle ---

    /** Connections open per company as each starts ({@link CompanyStarted}, after this). */
    @Override
    public void start() {
        running = true;
        ticker.scheduleWithFixedDelay(() -> connections.values().forEach(conn -> {
            try {
                TenantContext.run(conn.companyId, () -> syncIdentities(conn));
            } catch (RuntimeException e) {
                log.warn("feishu: phone matching failed for company {}: {}", conn.companyId, e.getMessage());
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
                    log.warn("feishu: lease pass failed: {}", e.getMessage());
                }
            });
        }, 30, 30, TimeUnit.SECONDS);
    }

    /** Renews the connection's lease, or takes it when this instance has no connection yet. */
    private void maintainLease() {
        String companyId = TenantContext.require();
        if (!integrations.ready(IntegrationService.FEISHU) || !modes.longConnection(EventSource.FEISHU)) {
            return;
        }
        if (connections.containsKey(companyId)) {
            if (!lease.renew(EventSource.FEISHU)) {
                reconnect(); // lost the lease: stop receiving on a connection we no longer own
            }
        } else if (lease.acquire(EventSource.FEISHU) > 0) {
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
