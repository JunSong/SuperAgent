package com.superagent.event.channel;

import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.channel.ChannelSendException;
import com.superagent.core.channel.ChannelSendOrigin;
import com.superagent.core.channel.ChannelSender;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.tenant.CompanyService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The queue: send on a tick, retry transient failures with backoff, and record every outbound message in the audit. */
class ChannelOutboxServiceTest {

    private final Map<String, ChannelOutboxMessage> rows = new ConcurrentHashMap<>();

    private final ChannelOutboxStore store = new ChannelOutboxStore() {
        @Override
        public boolean enqueue(ChannelOutboxMessage message) {
            return rows.putIfAbsent(message.id(), message) == null;
        }

        @Override
        public List<ChannelOutboxMessage> claimDue(Instant now, int limit) {
            return rows.values().stream()
                    .filter(m -> ChannelOutboxMessage.PENDING.equals(m.status()) && !m.nextAt().isAfter(now))
                    .limit(limit).toList();
        }

        @Override
        public void save(ChannelOutboxMessage message) {
            rows.put(message.id(), message);
        }

        @Override
        public List<ChannelOutboxMessage> recent(String owner, int limit) {
            return rows.values().stream().filter(m -> m.owner().equals(owner)).limit(limit).toList();
        }

        @Override
        public java.util.Optional<ChannelOutboxMessage> find(String id) {
            return java.util.Optional.ofNullable(rows.get(id));
        }
    };

    private static final class FakeSender implements ChannelSender {
        ChannelSendException failure;
        ChannelOutboxMessage sent;

        @Override
        public String type() {
            return "feishu";
        }

        @Override
        public void send(ChannelOutboxMessage message) throws ChannelSendException {
            if (failure != null) {
                throw failure;
            }
            sent = message;
        }
    }

    private final FakeSender sender = new FakeSender();
    private final ChannelOutboxService service =
            new ChannelOutboxService(store, List.of(sender), mock(CompanyService.class));

    @Test
    void aQueuedMessageIsSentOnTheNextTick() {
        ChannelOutboxMessage m = service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.SYSTEM, null);

        service.tick(Instant.now());

        assertThat(sender.sent).isNotNull();
        assertThat(sender.sent.id()).isEqualTo(m.id());
        assertThat(rows.get(m.id()).status()).isEqualTo(ChannelOutboxMessage.SENT);
    }

    @Test
    void aTransientFailureGoesBackToTheQueue() {
        ChannelOutboxMessage m = service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.SYSTEM, null);
        sender.failure = new ChannelSendException("down", true);
        Instant now = Instant.now();

        service.tick(now);

        ChannelOutboxMessage after = rows.get(m.id());
        assertThat(after.status()).isEqualTo(ChannelOutboxMessage.PENDING);
        assertThat(after.attempts()).isEqualTo(1);
        assertThat(after.nextAt()).isAfter(now);
    }

    @Test
    void aPermanentFailureEndsTheMessageWithItsReason() {
        ChannelOutboxMessage m = service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.SYSTEM, null);
        sender.failure = new ChannelSendException("not linked", false);

        service.tick(Instant.now());

        assertThat(rows.get(m.id()).status()).isEqualTo(ChannelOutboxMessage.FAILED);
        assertThat(rows.get(m.id()).error()).contains("not linked");
    }

    @Test
    void aProactiveSendGoesOutDirectly() {
        ChannelOutboxMessage m = service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.PROACTIVE, null);
        assertThat(m.status()).isEqualTo(ChannelOutboxMessage.PENDING);

        service.tick(Instant.now());

        assertThat(rows.get(m.id()).status()).isEqualTo(ChannelOutboxMessage.SENT);
    }

    @Test
    void recentClampsThePageForTheAdminView() {
        ChannelOutboxStore custom = mock(ChannelOutboxStore.class);
        ChannelOutboxService admin = new ChannelOutboxService(custom, List.of(), mock(CompanyService.class));
        when(custom.recentAll(200)).thenReturn(List.of());
        when(custom.recentAll(1)).thenReturn(List.of());

        assertThat(admin.recent(1000)).isEmpty();
        assertThat(admin.recent(-5)).isEmpty();

        verify(custom).recentAll(200);
        verify(custom).recentAll(1);
    }

    @Test
    void everyOutboundMessageIsRecordedInTheAudit() {
        java.util.List<String> events = new java.util.ArrayList<>();
        service.setAudit(new com.superagent.core.audit.AuditRecorder() {
            @Override
            public void record(String actor, String action, String targetType, String targetId, String targetName,
                               String detail) {
                events.add(actor + "|" + action + "|" + targetType + "|" + targetId + "|" + targetName + "|success|"
                        + detail);
            }

            @Override
            public void recordOutcome(String actor, String action, String targetType, String targetId,
                                      String targetName, String result, String detail) {
                events.add(actor + "|" + action + "|" + targetType + "|" + targetId + "|" + targetName + "|" + result
                        + "|" + detail);
            }
        });
        ChannelOutboxMessage sent = service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.PROACTIVE, null);
        service.tick(Instant.now());

        ChannelOutboxMessage failed = service.enqueue("u2", "feishu", "again", ChannelSendOrigin.SYSTEM, null);
        sender.failure = new ChannelSendException("not linked", false);
        service.tick(Instant.now());
        sender.failure = null;

        ChannelOutboxMessage retried = service.enqueue("u3", "feishu", "ok", ChannelSendOrigin.PASSIVE_REPLY, null);
        service.tick(Instant.now());

        assertThat(events).hasSize(3);
        assertThat(events.get(0)).startsWith("u1|channel.outbound|channel|" + sent.id() + "|飞书|success|")
                .contains("origin=proactive").contains("text=hi");
        assertThat(events.get(1)).startsWith("u2|channel.outbound|channel|" + failed.id() + "|飞书|failure|")
                .contains("error=not linked");
        assertThat(events.get(2)).startsWith("u3|channel.outbound|channel|" + retried.id() + "|飞书|success|")
                .contains("origin=passive_reply");
    }

    @Test
    void aChannelIsPacedWithinItsPerMinuteBudget() {
        service.setPerMinute(1);
        service.enqueue("u1", "feishu", "1", ChannelSendOrigin.SYSTEM, null);
        service.enqueue("u1", "feishu", "2", ChannelSendOrigin.SYSTEM, null);

        Instant now = Instant.now();
        service.tick(now);

        // Exactly one goes now; the other waits for the next window (which message is first is claim order).
        assertThat(rows.values()).filteredOn(m -> ChannelOutboxMessage.SENT.equals(m.status())).hasSize(1);
        ChannelOutboxMessage waiting = rows.values().stream()
                .filter(m -> ChannelOutboxMessage.PENDING.equals(m.status())).findFirst().orElseThrow();
        assertThat(waiting.nextAt()).isAfter(now);
    }

    @Test
    void aChannelCanOverrideTheDeployWideRateLimit() {
        service.setSettings(new SystemSettingStore() {
            @Override public Map<String, String> all() {
                return Map.of("channel.feishu.per-minute", "1");
            }

            @Override public void put(String key, String value) {
            }
        });
        service.enqueue("u1", "feishu", "1", ChannelSendOrigin.SYSTEM, null);
        service.enqueue("u1", "feishu", "2", ChannelSendOrigin.SYSTEM, null);

        Instant now = Instant.now();
        service.tick(now);

        assertThat(rows.values()).filteredOn(m -> ChannelOutboxMessage.SENT.equals(m.status())).hasSize(1);
        ChannelOutboxMessage waiting = rows.values().stream()
                .filter(m -> ChannelOutboxMessage.PENDING.equals(m.status())).findFirst().orElseThrow();
        assertThat(waiting.nextAt()).isAfter(now);
    }

    @Test
    void aSuccessfulSendReportsHowLongItTook() {
        ChannelHealthService health = mock(ChannelHealthService.class);
        service.setHealth(health);
        service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.SYSTEM, null);

        service.tick(Instant.now());

        verify(health).sent(eq("feishu"), anyLong());
    }

    @Test
    void aPassiveReplyNeedsNoApproval() {
        service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.PASSIVE_REPLY, null);
        assertThat(rows).hasSize(1);
    }

    @Test
    void theRequestedFormatReachesTheSender() {
        service.enqueue("u1", "feishu", "**周报**", ChannelSendOrigin.SYSTEM, null,
                ChannelOutboxMessage.MARKDOWN);

        service.tick(Instant.now());

        assertThat(sender.sent).isNotNull();
        assertThat(sender.sent.format()).isEqualTo(ChannelOutboxMessage.MARKDOWN);
    }

    @Test
    void aReplyKeepsItsDestinationThroughTheQueue() {
        ChannelOutboxMessage m = service.enqueue("u1", "feishu", "已收到", ChannelSendOrigin.PASSIVE_REPLY,
                null, ChannelOutboxMessage.TEXT, ChannelOutboxMessage.BOT, null, "1699999.000200");

        service.tick(Instant.now());

        assertThat(rows.get(m.id()).status()).isEqualTo(ChannelOutboxMessage.SENT);
        assertThat(sender.sent.destination()).isEqualTo("1699999.000200");
        assertThat(rows.get(m.id()).destination()).isEqualTo("1699999.000200");
    }

    @Test
    void aQueuedNotificationSettlesItsLogRow() {
        Map<String, com.superagent.core.notify.NotificationLog> log = new ConcurrentHashMap<>();
        com.superagent.core.notify.NotificationLog row =
                com.superagent.core.notify.NotificationLog.pending("u1", "feishu", "hi");
        log.put(row.id(), row);
        service.setNotificationLog(new com.superagent.core.notify.NotificationLogStore() {
            @Override public void save(com.superagent.core.notify.NotificationLog n) { log.put(n.id(), n); }
            @Override public java.util.Optional<com.superagent.core.notify.NotificationLog> find(String id) {
                return java.util.Optional.ofNullable(log.get(id));
            }
            @Override public List<com.superagent.core.notify.NotificationLog> recent(String owner, int limit) {
                return List.copyOf(log.values());
            }
        });
        service.enqueue("u1", "feishu", "hi", ChannelSendOrigin.SYSTEM, "notif:" + row.id());

        service.tick(Instant.now());
        assertThat(log.get(row.id()).status()).isEqualTo(com.superagent.core.notify.NotificationLog.SENT);

        // A permanent failure settles it as failed, with the reason, instead of leaving it pending.
        com.superagent.core.notify.NotificationLog second =
                com.superagent.core.notify.NotificationLog.pending("u1", "feishu", "again");
        log.put(second.id(), second);
        service.enqueue("u1", "feishu", "again", ChannelSendOrigin.SYSTEM, "notif:" + second.id());
        sender.failure = new ChannelSendException("not linked", false);

        service.tick(Instant.now());
        assertThat(log.get(second.id()).status()).isEqualTo(com.superagent.core.notify.NotificationLog.FAILED);
        assertThat(log.get(second.id()).error()).contains("not linked");
    }
}
