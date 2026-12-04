package com.neobank.common.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Repository
public class OutboxRepository {

    private final JdbcTemplate jdbcTemplate;

    public OutboxRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public List<OutboxEvent> claimBatch(int limit, String leaseOwner, Duration leaseDuration, int maxAttempts) {
        jdbcTemplate.update("""
                UPDATE outbox_events
                   SET status = 'DEAD_LETTER',
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS',
                       last_error_at = now()
                 WHERE status = 'CLAIMED'
                   AND lease_until < now()
                   AND attempt_count >= ?
                """, maxAttempts);

        return jdbcTemplate.query("""
                WITH candidates AS (
                    SELECT id
                      FROM outbox_events
                      WHERE (
                             status IN ('PENDING', 'RETRY_WAIT')
                             AND next_attempt_at <= now()
                             AND attempt_count < ?
                        )
                         OR (
                             status = 'CLAIMED'
                             AND lease_until < now()
                             AND attempt_count < ?
                        )
                     ORDER BY next_attempt_at, id
                     FOR UPDATE SKIP LOCKED
                     LIMIT ?
                )
                UPDATE outbox_events event
                   SET status = 'CLAIMED',
                       attempt_count = attempt_count + 1,
                       retry_count = retry_count + 1,
                       lease_owner = ?,
                       lease_until = now() + (? * INTERVAL '1 second')
                  FROM candidates
                 WHERE event.id = candidates.id
                RETURNING event.id, event.event_id, event.event_type,
                          event.payload::text, event.attempt_count, event.lease_owner
                """,
                (rs, rowNum) -> new OutboxEvent(
                        rs.getLong("id"),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload"),
                        rs.getInt("attempt_count"),
                        rs.getString("lease_owner")),
                maxAttempts,
                maxAttempts,
                limit,
                leaseOwner,
                leaseDuration.toSeconds());
    }

    @Transactional
    public void markPublished(OutboxEvent event) {
        int updated = jdbcTemplate.update("""
                UPDATE outbox_events
                   SET status = 'PUBLISHED',
                       published = true,
                       published_at = now(),
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = NULL,
                       last_error_at = NULL
                 WHERE id = ? AND status = 'CLAIMED' AND lease_owner = ?
                """, event.id(), event.leaseOwner());
        requireLease(updated);
    }

    @Transactional
    public boolean retryOrDeadLetter(OutboxEvent event, String errorCode, int maxAttempts, long delaySeconds) {
        String status = event.attemptCount() >= maxAttempts ? "DEAD_LETTER" : "RETRY_WAIT";
        int updated = jdbcTemplate.update("""
                UPDATE outbox_events
                   SET status = ?,
                       next_attempt_at = CASE WHEN ? = 'RETRY_WAIT'
                           THEN now() + (? * INTERVAL '1 second') ELSE next_attempt_at END,
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = ?,
                       last_error_at = now()
                 WHERE id = ? AND status = 'CLAIMED' AND lease_owner = ?
                """,
                status,
                status,
                delaySeconds,
                errorCode,
                event.id(),
                event.leaseOwner());
        requireLease(updated);
        return "DEAD_LETTER".equals(status);
    }

    private static void requireLease(int updated) {
        if (updated != 1) {
            throw new IllegalStateException("Outbox lease was lost before state update");
        }
    }

    public record OutboxEvent(
            long id,
            UUID eventId,
            String eventType,
            String payload,
            int attemptCount,
            String leaseOwner) {
    }
}
