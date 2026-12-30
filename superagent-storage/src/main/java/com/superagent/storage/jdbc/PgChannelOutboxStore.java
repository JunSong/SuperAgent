package com.superagent.storage.jdbc;

import com.superagent.core.channel.ChannelOutboxMessage;
import com.superagent.core.channel.ChannelOutboxStore;
import com.superagent.core.channel.ChannelSendOrigin;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** The outgoing queue, claimed row by row so two workers never take the same message. */
public class PgChannelOutboxStore implements ChannelOutboxStore {

    private final JdbcTemplate jdbc;

    public PgChannelOutboxStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private final RowMapper<ChannelOutboxMessage> mapper = (rs, i) -> new ChannelOutboxMessage(
            rs.getString("id"), rs.getString("owner"), rs.getString("channel"), rs.getString("body"),
            ChannelSendOrigin.valueOf(rs.getString("origin")),
            rs.getString("idempotency_key"), rs.getString("status"), rs.getInt("attempts"),
            PgTime.instant(rs, "next_at"), rs.getString("external_id"), rs.getString("error"),
            PgTime.instant(rs, "created_at"), PgTime.instant(rs, "updated_at"), rs.getString("format"),
            rs.getString("sender_identity"), rs.getString("attachments"), rs.getString("destination"));

    @Override
    public boolean enqueue(ChannelOutboxMessage m) {
        return jdbc.update("INSERT INTO channel_outbox (company_id, id, owner, channel, body, origin, "
                        + "idempotency_key, status, attempts, next_at, external_id, error, created_at, updated_at, format, "
                        + "sender_identity, attachments, destination) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                TenantSchema.company(), m.id(), m.owner(), m.channel(), m.body(), m.origin().name(),
                m.idempotencyKey(), m.status(), m.attempts(), PgTime.ts(m.nextAt()), m.externalId(), m.error(),
                PgTime.ts(m.createdAt()), PgTime.ts(m.updatedAt()), m.format(), m.senderIdentity(), m.attachments(),
                m.destination()) > 0;
    }

    @Override
    public List<ChannelOutboxMessage> claimDue(Instant now, int limit) {
        List<String> ids = jdbc.queryForList("SELECT id FROM channel_outbox WHERE company_id = ? AND status = 'pending' "
                        + "AND next_at <= ? ORDER BY next_at LIMIT ?",
                String.class, TenantSchema.company(), PgTime.ts(now), limit);
        List<ChannelOutboxMessage> claimed = new ArrayList<>();
        for (String id : ids) {
            int changed = jdbc.update("UPDATE channel_outbox SET status = 'sending', updated_at = ? "
                            + "WHERE company_id = ? AND id = ? AND status = 'pending'",
                    PgTime.ts(Instant.now()), TenantSchema.company(), id);
            if (changed == 1) {
                jdbc.query("SELECT * FROM channel_outbox WHERE company_id = ? AND id = ?", mapper,
                        TenantSchema.company(), id).stream().findFirst().ifPresent(claimed::add);
            }
        }
        return claimed;
    }

    @Override
    public void save(ChannelOutboxMessage m) {
        jdbc.update("UPDATE channel_outbox SET status = ?, attempts = ?, next_at = ?, external_id = ?, error = ?, "
                        + "updated_at = ? WHERE company_id = ? AND id = ?",
                m.status(), m.attempts(), PgTime.ts(m.nextAt()), m.externalId(), m.error(), PgTime.ts(m.updatedAt()),
                TenantSchema.company(), m.id());
    }

    @Override
    public List<ChannelOutboxMessage> recent(String owner, int limit) {
        return jdbc.query("SELECT * FROM channel_outbox WHERE company_id = ? AND owner = ? "
                + "ORDER BY created_at DESC LIMIT ?", mapper, TenantSchema.company(), owner, limit);
    }

    @Override
    public List<ChannelOutboxMessage> recentAll(int limit) {
        return jdbc.query("SELECT * FROM channel_outbox WHERE company_id = ? ORDER BY created_at DESC LIMIT ?",
                mapper, TenantSchema.company(), limit);
    }

    @Override
    public java.util.Optional<ChannelOutboxMessage> find(String id) {
        return jdbc.query("SELECT * FROM channel_outbox WHERE company_id = ? AND id = ?", mapper,
                TenantSchema.company(), id).stream().findFirst();
    }

    @Override
    public java.util.Optional<ChannelOutboxMessage> findByExternal(String channel, String externalId) {
        if (externalId == null || externalId.isBlank()) {
            return java.util.Optional.empty();
        }
        return jdbc.query("SELECT * FROM channel_outbox WHERE company_id = ? AND channel = ? AND external_id = ? "
                        + "ORDER BY updated_at DESC LIMIT 1", mapper,
                TenantSchema.company(), channel, externalId).stream().findFirst();
    }

    @Override
    public int deleteBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM channel_outbox WHERE company_id = ? AND updated_at < ? "
                        + "AND status IN ('sent', 'failed')",
                TenantSchema.company(), PgTime.ts(cutoff));
    }

    @Override
    public Backlog backlog() {
        return jdbc.queryForObject("SELECT COUNT(*) AS pending, MIN(created_at) AS oldest FROM channel_outbox "
                        + "WHERE company_id = ? AND status = 'pending'",
                (rs, i) -> new Backlog(rs.getInt("pending"), PgTime.instant(rs, "oldest")),
                TenantSchema.company());
    }

    @Override
    public Backlog backlog(String channel) {
        return jdbc.queryForObject("SELECT COUNT(*) AS pending, MIN(created_at) AS oldest FROM channel_outbox "
                        + "WHERE company_id = ? AND channel = ? AND status = 'pending'",
                (rs, i) -> new Backlog(rs.getInt("pending"), PgTime.instant(rs, "oldest")),
                TenantSchema.company(), channel);
    }

}
