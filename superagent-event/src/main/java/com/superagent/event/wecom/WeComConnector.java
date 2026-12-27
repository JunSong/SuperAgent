package com.superagent.event.wecom;

import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelSendException;
import com.superagent.core.channel.ChannelSender;
import com.superagent.core.tenant.TenantContext;
import com.superagent.event.InboxService;
import com.superagent.event.channel.ChannelCapabilities;
import com.superagent.event.channel.ChannelAddressing;
import com.superagent.event.channel.ChannelConnector;
import com.superagent.event.channel.ChannelIdentityService;
import com.superagent.event.channel.ChannelIds;
import com.superagent.event.channel.ChannelMediaService;
import com.superagent.event.channel.ChannelWebhook;
import com.superagent.files.FileService;
import com.superagent.platform.integration.IntegrationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The company's WeCom (企业微信) app: one self-built app per company, reached by its own callback URL
 * ({@code /api/v1/wecom/callback/<company>}). Only what an app is given arrives here — a one-to-one chat with the
 * app, or a group message that @-mentions it; another company's messages are refused by the corp id inside the
 * ciphertext. Employees link by sending the bind code from the Connectors page (WeCom hands us a userid, not a phone
 * number). Alerts go back to each linked employee as an application message.
 */
@Component
public class WeComConnector implements ChannelConnector, ChannelWebhook, ChannelSender {

    private static final Logger log = LoggerFactory.getLogger(WeComConnector.class);
    private static final Duration HINT_EVERY = Duration.ofHours(12);

    private record Settings(String corpId, String agentId, String secret, String token, String aesKey) {
        boolean ready() {
            return notBlank(corpId) && notBlank(agentId) && notBlank(secret) && notBlank(token) && notBlank(aesKey);
        }
    }

    private final IntegrationService integrations;
    private final EventSourceStore links;
    private final ChannelIdentityService identities;
    private final InboxService inbox;
    private final ChannelMediaService media;
    private final ChannelAddressing addressing;
    private final WeComClient client;
    private final com.superagent.core.user.UserStore users;
    private FileService files; // null in tests: no outbound attachments
    private com.superagent.event.channel.ChannelHealthService health; // null in tests
    /** WeCom wants its callback answered within seconds: the work happens here, after the ack. */
    private final ExecutorService worker = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "wecom-callback");
        t.setDaemon(true);
        return t;
    });

    public WeComConnector(IntegrationService integrations, EventSourceStore links, ChannelIdentityService identities,
                          InboxService inbox, ChannelMediaService media, ChannelAddressing addressing,
                          WeComClient client, com.superagent.core.user.UserStore users) {
        this.integrations = integrations;
        this.links = links;
        this.identities = identities;
        this.inbox = inbox;
        this.media = media;
        this.addressing = addressing;
        this.client = client;
        this.users = users;
    }

    @Override
    public String type() {
        return EventSource.WECOM;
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
    void setFiles(FileService files) {
        this.files = files;
    }

    @Override
    public String verify(String companyId, Map<String, String> query) {
        return verify(companyId, query.get("msg_signature"), query.get("timestamp"), query.get("nonce"),
                query.get("echostr"));
    }

    @Override
    public String receive(String companyId, Map<String, String> query, String body) {
        return receive(companyId, query.get("msg_signature"), query.get("timestamp"), query.get("nonce"), body);
    }

    @EventListener(ApplicationReadyEvent.class)
    void register() {
        inbox.registerNotifier(EventSource.WECOM, this::notifyOwner);
    }

    /** WeCom's URL check: the plaintext to echo back, or null when the signature or the company is wrong. */
    public String verify(String companyId, String signature, String timestamp, String nonce, String echoStr) {
        String[] out = new String[1];
        TenantContext.run(companyId, () -> {
            Settings settings = settings();
            if (!settings.ready() || echoStr == null) {
                return;
            }
            try {
                WeComCrypto crypto = new WeComCrypto(settings.token(), settings.aesKey(), settings.corpId());
                if (crypto.valid(signature, timestamp, nonce, echoStr)) {
                    out[0] = crypto.decrypt(echoStr);
                }
            } catch (RuntimeException e) {
                log.warn("wecom: URL check failed: {}", e.getMessage());
            }
        });
        return out[0];
    }

    /** A callback message: acked at once, then decrypted and stored (or answered, for a bind code). */
    public String receive(String companyId, String signature, String timestamp, String nonce, String body) {
        String encrypt = WeComMessage.encryptOf(body);
        if (encrypt == null) {
            return "";
        }
        worker.execute(() -> TenantContext.run(companyId,
                () -> handle(companyId, signature, timestamp, nonce, encrypt, body)));
        return "";
    }

    private void handle(String companyId, String signature, String timestamp, String nonce, String encrypt, String raw) {
        try {
            Settings settings = settings();
            if (!settings.ready()) {
                return;
            }
            Set<String> active = new java.util.HashSet<>();
            for (com.superagent.core.user.User u : users.listUsers()) {
                if (u.enabled()) {
                    active.add(u.id());
                }
            }
            identities.prune(EventSource.WECOM, settings.corpId(), active);
            WeComCrypto crypto = new WeComCrypto(settings.token(), settings.aesKey(), settings.corpId());
            if (!crypto.valid(signature, timestamp, nonce, encrypt)) {
                log.warn("wecom: callback signature rejected");
                if (health != null) {
                    health.verifyFailed(EventSource.WECOM);
                }
                return;
            }
            String xml = crypto.decrypt(encrypt);
            WeComMessage m = WeComMessage.parse(xml);
            if (m == null) {
                return;
            }
            if (WeComMessage.EVENT.equals(m.msgType())) {
                if ("subscribe".equals(m.event())) {
                    send(settings, m.fromUser(), "已连接到 SuperAgent。请在 SuperAgent 的「连接」页面找到企业微信，把你看到的绑定码用「绑定 <绑定码>」发给我。");
                }
                return;
            }
            if (bind(settings, m.fromUser(), m.content())) {
                return;
            }
            String owner = owners(settings).get(m.fromUser());
            if (owner == null) {
                hint(settings, m.fromUser());
                return;
            }
            String text = WeComMessage.textOf(m);
            boolean direct = m.chatId() == null || m.chatId().isBlank();
            String messageKey = m.msgId() == null ? m.createTime() + ":" + text : m.msgId();
            Instant occurred = m.createTime() > 0 ? Instant.ofEpochSecond(m.createTime()) : Instant.now();
            ChannelAddressing.Inbound inbound = new ChannelAddressing.Inbound(EventSource.WECOM, m.chatId(), direct,
                    m.fromUser(), Set.of(), Set.of());
            ChannelAddressing.Delivery delivery = addressing.address(inbound,
                    id -> Optional.ofNullable(owners(settings).get(id)));
            String mediaOwner = delivery.toProject() ? delivery.projectOwner() : owner;
            if (m.mediaId() != null) {
                try {
                    byte[] bytes = client.download(settings.corpId(), settings.secret(), m.mediaId());
                    media.save(mediaOwner, EventSource.WECOM, messageKey, m.mediaId(), m.attachmentName(),
                            WeComMessage.mimeOf(m.msgType()), bytes);
                } catch (Exception e) {
                    log.warn("wecom: could not fetch attachment: {}", e.getMessage());
                }
            }
            if (delivery.toProject()) {
                EventSource projectSource = links.find(delivery.projectOwner(), EventSource.WECOM).orElse(null);
                if (projectSource != null && projectSource.enabled() && projectSource.linkedTo(settings.corpId())) {
                    inbox.ingest(projectSource, new InboxEvent(
                            ChannelIds.messageId(EventSource.WECOM, messageKey, projectSource.owner()),
                            projectSource.owner(), EventSource.WECOM, m.msgId(), m.chatId(), "群聊", "group", null,
                            m.fromUser(), m.fromUser(), text, true, raw, EventPriority.P2, null, false, null,
                            occurred, Instant.now(), Instant.now(),
                            m.msgType(), m.msgId(), "user", null, null, null, null, delivery.projectId()),
                            false, false);
                    return;
                }
            }
            EventSource source = links.find(owner, EventSource.WECOM).orElse(null);
            if (source == null || !source.enabled()) {
                return;
            }
            InboxEvent e = new InboxEvent(
                    ChannelIds.messageId(EventSource.WECOM, messageKey, owner),
                    owner, EventSource.WECOM, m.msgId(), m.chatId(), direct ? "私聊" : "群聊",
                    direct ? "p2p" : "group", null, m.fromUser(), m.fromUser(), text, direct || supports(m), raw,
                    EventPriority.P2, null, false, null, occurred, Instant.now(), Instant.now(),
                    m.msgType(), m.msgId(), "user", null, null, null, null);
            inbox.ingest(source, e, direct, false);
        } catch (RuntimeException e) {
            log.warn("wecom message dropped: {}", e.getMessage(), e);
        }
    }

    /** Group messages only reach an app when it is @-mentioned: that is the owner being mentioned. */
    private static boolean supports(WeComMessage m) {
        return m.chatId() != null && !m.chatId().isBlank();
    }

    /** "绑定 XXXX": links the sender's WeCom userid to that employee. */
    private boolean bind(Settings settings, String userId, String text) {
        ChannelIdentityService.BindResult r =
                identities.bind(EventSource.WECOM, settings.corpId(), settings.corpId(), userId, text);
        switch (r.outcome()) {
            case NOT_A_BIND -> {
                return false;
            }
            case LOCKED -> send(settings, userId, "绑定码错误次数过多，请联系管理员。");
            case BAD_CODE -> send(settings, userId, "绑定码不正确或已失效，请在 SuperAgent 的「连接」页面重新生成。");
            case LINKED -> {
                log.info("wecom: {} linked by bind code", r.owner());
                send(settings, userId, "已关联。发给我的消息和群里提到我的消息会交给你的 SuperAgent，紧急的事会私聊提醒你。");
            }
        }
        return true;
    }

    /** userid → username for everyone linked under this app. */
    private Map<String, String> owners(Settings settings) {
        return identities.owners(EventSource.WECOM, settings.corpId());
    }

    /** Someone the app doesn't know wrote to it: tell them how to link, now and then. */
    private void hint(Settings settings, String userId) {
        if (!identities.hintAllowed(settings.corpId() + "/" + userId, HINT_EVERY)) {
            return;
        }
        send(settings, userId, "你的企业微信还没有关联 SuperAgent。请在 SuperAgent 的「连接」页面找到企业微信，把你看到的绑定码用「绑定 <绑定码>」发给我。");
    }

    /** Pushes a short alert to an employee's WeCom chat (only when they are linked under the current app). */
    private void notifyOwner(EventSource source, String text) {
        Settings settings = settings();
        if (!settings.ready() || !source.linkedTo(settings.corpId())) {
            return;
        }
        send(settings, source.ownerExternalId(), text);
    }

    private void send(Settings settings, String userId, String text) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        client.send(settings.corpId(), settings.secret(), settings.agentId(), userId, text);
    }

    @Override
    public void send(ChannelOutboxMessage message) throws ChannelSendException {
        if (ChannelOutboxMessage.EMPLOYEE.equals(message.senderIdentity())) {
            throw new ChannelSendException("企业微信不支持以员工身份发送消息", false);
        }
        Settings settings = settings();
        if (!settings.ready()) {
            throw new ChannelSendException("企业微信配置不完整", false);
        }
        EventSource source = links.find(message.owner(), EventSource.WECOM).orElse(null);
        if (source == null || !source.enabled()) {
            throw new ChannelSendException("该员工没有启用企业微信", false);
        }
        if (!source.linkedTo(settings.corpId())) {
            throw new ChannelSendException("该员工还没有关联企业微信", false);
        }
        try {
            boolean rich = ChannelOutboxMessage.MARKDOWN.equalsIgnoreCase(message.format())
                    || ChannelOutboxMessage.CARD.equalsIgnoreCase(message.format());
            client.sendNow(settings.corpId(), settings.secret(), settings.agentId(),
                    source.ownerExternalId(), message.body(), rich);
            for (String fileId : message.attachmentIds()) {
                sendAttachment(settings, source.ownerExternalId(), message.owner(), fileId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ChannelSendException("发送被中断", true);
        } catch (IOException | RuntimeException e) {
            throw new ChannelSendException(e.getMessage(), true);
        }
    }

    /** One Files file: uploaded as media, then sent as its own image or file message. */
    private void sendAttachment(Settings settings, String userId, String owner, String fileId)
            throws IOException, InterruptedException {
        if (files == null) {
            throw new IOException("附件服务不可用");
        }
        FileService.Content content = files.content(fileId, owner);
        byte[] bytes;
        try (java.io.InputStream in = content.resource().getInputStream()) {
            bytes = in.readAllBytes();
        }
        boolean image = content.mimeType() != null && content.mimeType().startsWith("image/");
        String mediaId = client.uploadMedia(settings.corpId(), settings.secret(), image ? "image" : "file",
                content.name(), bytes);
        client.sendMediaNow(settings.corpId(), settings.secret(), settings.agentId(), userId,
                image ? "image" : "file", mediaId);
    }

    private Settings settings() {
        return new Settings(integrations.value(IntegrationService.WECOM, "corpId").orElse(null),
                integrations.value(IntegrationService.WECOM, "agentId").orElse(null),
                integrations.value(IntegrationService.WECOM, "secret").orElse(null),
                integrations.value(IntegrationService.WECOM, "callbackToken").orElse(null),
                integrations.value(IntegrationService.WECOM, "encodingAesKey").orElse(null));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
