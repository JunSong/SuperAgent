package com.superagent.event.channel;

import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.channel.ChannelSendOrigin;
import com.superagent.core.notify.NotificationLog;
import com.superagent.core.notify.NotificationLogStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A read event points back at the outbox row, and from there at the notification it carried. */
class ChannelReceiptServiceTest {

    private final Map<String, ChannelOutboxMessage> outbox = new LinkedHashMap<>();
    private final Map<String, NotificationLog> log = new LinkedHashMap<>();

    private final ChannelOutboxStore outboxStore = new ChannelOutboxStore() {
        @Override public boolean enqueue(ChannelOutboxMessage m) { outbox.put(m.id(), m); return true; }
        @Override public List<ChannelOutboxMessage> claimDue(Instant now, int limit) { return List.of(); }
        @Override public void save(ChannelOutboxMessage m) { outbox.put(m.id(), m); }
        @Override public List<ChannelOutboxMessage> recent(String owner, int limit) { return List.of(); }
        @Override public Optional<ChannelOutboxMessage> find(String id) { return Optional.ofNullable(outbox.get(id)); }
        @Override public Optional<ChannelOutboxMessage> findByExternal(String channel, String externalId) {
            return outbox.values().stream()
                    .filter(m -> m.channel().equals(channel) && externalId.equals(m.externalId()))
                    .findFirst();
        }
    };

    private final NotificationLogStore logStore = new NotificationLogStore() {
        @Override public void save(NotificationLog n) { log.put(n.id(), n); }
        @Override public Optional<NotificationLog> find(String id) { return Optional.ofNullable(log.get(id)); }
        @Override public List<NotificationLog> recent(String owner, int limit) { return List.copyOf(log.values()); }
    };

    private final ChannelReceiptService receipts = new ChannelReceiptService(outboxStore, logStore);

    private void posted(String channelId, String idempotencyKey) {
        outbox.put(channelId, new ChannelOutboxMessage("o-" + channelId, "ada", "feishu", "hi",
                ChannelSendOrigin.SYSTEM, idempotencyKey, ChannelOutboxMessage.SENT, 1, Instant.now(), channelId,
                null, Instant.now(), Instant.now(), ChannelOutboxMessage.TEXT, ChannelOutboxMessage.BOT, null, null));
    }

    @Test
    void aReadMarksTheNotificationBehindTheMessage() {
        NotificationLog row = NotificationLog.pending("ada", "feishu", "老板在等你回复").sent();
        log.put(row.id(), row);
        posted("om_1", "notif:" + row.id());

        assertThat(receipts.read("feishu", List.of("om_1"))).isEqualTo(1);

        assertThat(log.get(row.id()).status()).isEqualTo(NotificationLog.READ);
        assertThat(receipts.read("feishu", List.of("om_1"))).isZero(); // already read
    }

    @Test
    void unknownMessagesAndOrdinaryRepliesAreLeftAlone() {
        posted("om_2", null); // a normal reply, not a notification

        assertThat(receipts.read("feishu", List.of("om_2", "om_missing"))).isZero();
        assertThat(log).isEmpty();
    }

    @Test
    void anotherChannelsIdDoesNotMatch() {
        NotificationLog row = NotificationLog.pending("ada", "feishu", "hi").sent();
        log.put(row.id(), row);
        posted("om_3", "notif:" + row.id());

        assertThat(receipts.read("slack", List.of("om_3"))).isZero();
        assertThat(log.get(row.id()).status()).isEqualTo(NotificationLog.SENT);
    }
}
