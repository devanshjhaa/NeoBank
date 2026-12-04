package com.neobank.topup.webhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Repository
public class WebhookInboxRepository {

    private final JdbcTemplate jdbcTemplate;

    public WebhookInboxRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public IngestResult accept(String eventId, String eventType, byte[] rawPayload) {
        String payloadHash = sha256(rawPayload);
        int inserted = jdbcTemplate.update("""
                INSERT INTO provider_webhook_inbox (
                    provider, provider_event_id, event_type, payload_sha256,
                    raw_payload, signature_verified, status
                )
                VALUES ('RAZORPAY', ?, ?, ?, ?, true, 'RECEIVED')
                ON CONFLICT (provider, provider_event_id) DO NOTHING
                """, eventId, eventType, payloadHash, rawPayload);
        if (inserted == 1) {
            return IngestResult.ACCEPTED;
        }

        String existingHash = jdbcTemplate.queryForObject("""
                SELECT payload_sha256
                  FROM provider_webhook_inbox
                 WHERE provider = 'RAZORPAY' AND provider_event_id = ?
                """, String.class, eventId);
        if (MessageDigest.isEqual(
                existingHash.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                payloadHash.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            return IngestResult.DUPLICATE;
        }

        jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET conflict_count = conflict_count + 1,
                       last_conflict_payload_sha256 = ?,
                       last_conflict_at = now(),
                       conflict_reviewed_at = NULL,
                       conflict_reviewed_by = NULL,
                       conflict_review_reason = NULL,
                       conflict_review_evidence = NULL,
                       last_error_code = 'EVENT_ID_PAYLOAD_CONFLICT',
                       last_error_at = now()
                 WHERE provider = 'RAZORPAY' AND provider_event_id = ?
                """, payloadHash, eventId);
        return IngestResult.CONFLICT;
    }

    @Transactional
    public List<InboxEvent> claimBatch(int limit, String leaseOwner, Duration leaseDuration) {
        return jdbcTemplate.query("""
                WITH candidates AS (
                    SELECT id
                      FROM provider_webhook_inbox
                     WHERE (status IN ('RECEIVED', 'RETRY')
                            AND (next_attempt_at IS NULL OR next_attempt_at <= now()))
                        OR (status = 'PROCESSING' AND lease_until < now())
                     ORDER BY received_at, id
                     FOR UPDATE SKIP LOCKED
                     LIMIT ?
                )
                UPDATE provider_webhook_inbox inbox
                   SET status = 'PROCESSING',
                       attempts = attempts + 1,
                       lease_owner = ?,
                       lease_until = now() + (? * INTERVAL '1 second')
                  FROM candidates
                 WHERE inbox.id = candidates.id
                RETURNING inbox.id, inbox.provider_event_id, inbox.event_type,
                          inbox.raw_payload, inbox.attempts
                """,
                (rs, rowNum) -> new InboxEvent(
                        rs.getLong("id"),
                        rs.getString("provider_event_id"),
                        rs.getString("event_type"),
                        rs.getBytes("raw_payload"),
                        rs.getInt("attempts"),
                        leaseOwner),
                limit,
                leaseOwner,
                leaseDuration.toSeconds());
    }

    @Transactional
    public void markProcessed(InboxEvent event) {
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET status = 'PROCESSED',
                       processed_at = now(),
                       next_attempt_at = NULL,
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = NULL,
                       last_error_at = NULL
                 WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                """, event.id(), event.leaseOwner());
        requireLease(updated);
    }

    @Transactional
    public boolean retryOrDeadLetter(InboxEvent event, String errorCode, int maxAttempts) {
        if (event.attempts() >= maxAttempts) {
            deadLetter(event, errorCode);
            return true;
        }

        long delaySeconds = Math.min(3600L, 5L << Math.min(event.attempts() - 1, 9));
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET status = 'RETRY',
                       next_attempt_at = now() + (? * INTERVAL '1 second'),
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = ?,
                       last_error_at = now()
                 WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                """, delaySeconds, errorCode, event.id(), event.leaseOwner());
        requireLease(updated);
        return false;
    }

    @Transactional
    public void deadLetter(InboxEvent event, String errorCode) {
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET status = 'DEAD_LETTER',
                       next_attempt_at = NULL,
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = ?,
                       last_error_at = now()
                 WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                """, errorCode, event.id(), event.leaseOwner());
        requireLease(updated);
    }

    private static void requireLease(int updated) {
        if (updated != 1) {
            throw new IllegalStateException("Webhook inbox lease was lost before state update");
        }
    }

    private static String sha256(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    public record InboxEvent(
            long id,
            String eventId,
            String eventType,
            byte[] rawPayload,
            int attempts,
            String leaseOwner) {
    }

    public enum IngestResult {
        ACCEPTED,
        DUPLICATE,
        CONFLICT
    }
}
