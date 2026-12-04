package com.superagent.event.wecom;

import com.superagent.core.inbox.EventPriority;
import com.superagent.core.inbox.EventSource;
import com.superagent.core.inbox.EventSourceStore;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.tenant.TenantContext;
import com.superagent.event.InboxService;
import com.superagent.platform.integration.IntegrationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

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
public class WeComConnector {

    private static final Logger log = LoggerFactory.getLogger(WeComConnector.class);
    static final Pattern BIND = Pattern.compile("^\\s*绑定\\s*([A-Za-z0-9]{4,16})\\s*$");
    private static final Duration HINT_EVERY = Duration.ofHours(12);
    private static final int MAX_BIND_FAILURES = 5;
    private static final String DIGEST_TIME = "09:00";

    private record Settings(String corpId, String agentId, String secret, String token, String aesKey) {
        boolean ready() {
            return notBlank(corpId) && notBlank(agentId) && notBlank(secret) && notBlank(token) && notBlank(aesKey);
        }
    }

    private final IntegrationService integrations;
    private final EventSourceStore links;
    private final InboxService inbox;
    private final WeComClient client;
    private final Map<String, Instant> hinted = new ConcurrentHashMap<>();
    private final Map<String, Integer> bindFailures = new ConcurrentHashMap<>();
    /** WeCom wants its callback answered within seconds: the work happens here, after the ack. */
    private final ExecutorService worker = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "wecom-callback");
        t.setDaemon(true);
        return t;
    });

    public WeComConnector(IntegrationService integrations, EventSourceStore links, InboxService inbox, WeComClient client) {
        this.integrations = integrations;
        this.links = links;
        this.inbox = inbox;
        this.client = client;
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
            WeComCrypto crypto = new WeComCrypto(settings.token(), settings.aesKey(), settings.corpId());
            if (!crypto.valid(signature, timestamp, nonce, encrypt)) {
                log.warn("wecom: callback signature rejected");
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
            String text = m.content();
            if (!WeComMessage.TEXT.equals(m.msgType())) {
                // Images, files and voice need media download first: not stored, so the sender is told plainly.
                send(settings, m.fromUser(), "目前只接收文字消息；图片和文件请发在 SuperAgent 里。");
                return;
            }
            if (bind(settings, m.fromUser(), text)) {
                return;
            }
            String owner = owners(settings).get(m.fromUser());
            if (owner == null) {
                hint(settings, m.fromUser());
                return;
            }
            EventSource source = links.find(owner, EventSource.WECOM).orElse(null);
            if (source == null || !source.enabled()) {
                return;
            }
            boolean direct = m.chatId() == null || m.chatId().isBlank();
            InboxEvent e = new InboxEvent(
                    UUID.nameUUIDFromBytes(("wecom:" + (m.msgId() == null ? m.createTime() + ":" + text : m.msgId()) + ":" + owner)
                            .getBytes(StandardCharsets.UTF_8)).toString(),
                    owner, EventSource.WECOM, m.msgId(), m.chatId(), direct ? "私聊" : "群聊",
                    direct ? "p2p" : "group", null, m.fromUser(), m.fromUser(), text, direct || supports(m), raw,
                    EventPriority.P2, null, false, null,
                    m.createTime() > 0 ? Instant.ofEpochSecond(m.createTime()) : Instant.now(), Instant.now(), Instant.now());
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
        Matcher m = BIND.matcher(text == null ? "" : text);
        if (!m.matches()) {
            return false;
        }
        String tries = settings.corpId() + "/" + userId;
        if (bindFailures.getOrDefault(tries, 0) >= MAX_BIND_FAILURES) {
            send(settings, userId, "绑定码错误次数过多，请联系管理员。");
            return true;
        }
        Optional<EventSource> match = links.list().stream()
                .filter(s -> EventSource.WECOM.equals(s.type()) && m.group(1).equalsIgnoreCase(s.bindCode()))
                .findFirst();
        if (match.isPresent()) {
            bindFailures.remove(tries);
            link(settings.corpId(), match.get().owner(), userId);
            log.info("wecom: {} linked by bind code", match.get().owner());
            send(settings, userId, "已关联。发给我的消息和群里提到我的消息会交给你的 SuperAgent，紧急的事会私聊提醒你。");
        } else {
            bindFailures.merge(tries, 1, Integer::sum);
            send(settings, userId, "绑定码不正确或已失效，请在 SuperAgent 的「连接」页面重新生成。");
        }
        return true;
    }

    /** Records {@code userId} as {@code owner}'s WeCom account under this company's app. */
    private void link(String corpId, String owner, String userId) {
        EventSource cur = links.find(owner, EventSource.WECOM).orElse(null);
        links.list().stream().filter(s -> EventSource.WECOM.equals(s.type()) && !s.owner().equals(owner)
                        && s.linkedTo(corpId) && userId.equals(s.ownerExternalId()))
                .forEach(s -> links.save(s.withBinding(s.appId(), null))); // a WeCom account has one owner
        links.save(cur == null
                ? EventSource.create(owner, EventSource.WECOM, corpId, userId, null, DIGEST_TIME, ZoneId.systemDefault().getId(),
                LocalDate.now())
                : cur.withBinding(corpId, userId));
    }

    /** userid → username for everyone linked under this app. */
    private Map<String, String> owners(Settings settings) {
        Map<String, String> out = new java.util.HashMap<>();
        for (EventSource s : links.listEnabled(EventSource.WECOM)) {
            if (s.linkedTo(settings.corpId())) {
                out.put(s.ownerExternalId(), s.owner());
            }
        }
        return out;
    }

    /** Someone the app doesn't know wrote to it: tell them how to link, now and then. */
    private void hint(Settings settings, String userId) {
        String key = settings.corpId() + "/" + userId;
        Instant last = hinted.get(key);
        if (last != null && Instant.now().isBefore(last.plus(HINT_EVERY))) {
            return;
        }
        hinted.put(key, Instant.now());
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
