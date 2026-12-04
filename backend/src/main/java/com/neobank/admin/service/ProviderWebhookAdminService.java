package com.neobank.admin.service;

import com.neobank.admin.dto.AdminReviewDispositionRequest;
import com.neobank.admin.dto.ProviderWebhookAdminEventResponse;
import com.neobank.admin.dto.ProviderWebhookConflictResponse;
import com.neobank.admin.dto.ProviderWebhookDeadLetterResponse;
import com.neobank.common.exception.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

@Service
public class ProviderWebhookAdminService {

    private final JdbcTemplate jdbcTemplate;

    public ProviderWebhookAdminService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public List<ProviderWebhookDeadLetterResponse> listDeadLetters(Long beforeId, int limit) {
        return jdbcTemplate.query("""
                SELECT id, provider_event_id, event_type, attempts, conflict_count,
                       last_error_code, received_at, last_error_at
                  FROM provider_webhook_inbox
                 WHERE status = 'DEAD_LETTER'
                   AND (CAST(? AS BIGINT) IS NULL OR id < ?)
                 ORDER BY id DESC
                 LIMIT ?
                """, ProviderWebhookAdminService::mapDeadLetter, beforeId, beforeId, limit);
    }

    @Transactional(readOnly = true)
    public List<ProviderWebhookConflictResponse> listUnreviewedConflicts(Long beforeId, int limit) {
        return jdbcTemplate.query("""
                SELECT id, provider_event_id, event_type, conflict_count,
                       payload_sha256, last_conflict_payload_sha256,
                       received_at, last_conflict_at
                  FROM provider_webhook_inbox
                 WHERE conflict_count > 0
                   AND conflict_reviewed_at IS NULL
                   AND (CAST(? AS BIGINT) IS NULL OR id < ?)
                 ORDER BY id DESC
                 LIMIT ?
                """, ProviderWebhookAdminService::mapConflict, beforeId, beforeId, limit);
    }

    @Transactional(readOnly = true)
    public List<ProviderWebhookAdminEventResponse> listEvents(long inboxId) {
        ensureInboxExists(inboxId);
        return jdbcTemplate.query("""
                SELECT id, provider_webhook_inbox_id, actor_user_id, action, reason,
                       evidence_reference, previous_error_code, previous_attempts, created_at
                  FROM provider_webhook_admin_events
                 WHERE provider_webhook_inbox_id = ?
                 ORDER BY id
                """, ProviderWebhookAdminService::mapEvent, inboxId);
    }

    @Transactional
    public void replay(
            long inboxId,
            long actorUserId,
            AdminReviewDispositionRequest request) {
        PreviousState previous = lockDeadLetter(inboxId);
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET status = 'RETRY',
                       attempts = 0,
                       next_attempt_at = now(),
                       lease_owner = NULL,
                       lease_until = NULL,
                       last_error_code = NULL,
                       last_error_at = NULL
                 WHERE id = ? AND status = 'DEAD_LETTER'
                """, inboxId);
        requireUpdated(updated, "WEBHOOK_NOT_REPLAYABLE");
        recordAction(inboxId, actorUserId, "REPLAY_REQUESTED", request, previous);
    }

    @Transactional
    public void dismiss(
            long inboxId,
            long actorUserId,
            AdminReviewDispositionRequest request) {
        PreviousState previous = lockDeadLetter(inboxId);
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET status = 'DISMISSED',
                       next_attempt_at = NULL,
                       lease_owner = NULL,
                       lease_until = NULL
                 WHERE id = ? AND status = 'DEAD_LETTER'
                """, inboxId);
        requireUpdated(updated, "WEBHOOK_NOT_DISMISSIBLE");
        recordAction(inboxId, actorUserId, "DISMISSED_WITH_REASON", request, previous);
    }

    @Transactional
    public void reviewConflict(
            long inboxId,
            long actorUserId,
            AdminReviewDispositionRequest request) {
        PreviousState previous = lockUnreviewedConflict(inboxId);
        int updated = jdbcTemplate.update("""
                UPDATE provider_webhook_inbox
                   SET conflict_reviewed_at = now(),
                       conflict_reviewed_by = ?,
                       conflict_review_reason = ?,
                       conflict_review_evidence = ?
                 WHERE id = ?
                   AND conflict_count = ?
                   AND conflict_reviewed_at IS NULL
                """,
                actorUserId,
                request.reason().trim(),
                request.evidenceReference().trim(),
                inboxId,
                previous.conflictCount());
        requireUpdated(updated, "WEBHOOK_CONFLICT_ALREADY_REVIEWED");
        recordAction(inboxId, actorUserId, "CONFLICT_REVIEWED", request, previous);
    }

    private PreviousState lockDeadLetter(long inboxId) {
        List<PreviousState> states = jdbcTemplate.query("""
                SELECT attempts, conflict_count, last_error_code
                  FROM provider_webhook_inbox
                 WHERE id = ? AND status = 'DEAD_LETTER'
                 FOR UPDATE
                """,
                (rs, rowNum) -> new PreviousState(
                        rs.getInt("attempts"),
                        rs.getInt("conflict_count"),
                        rs.getString("last_error_code")),
                inboxId);
        if (!states.isEmpty()) {
            return states.get(0);
        }

        if (!Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM provider_webhook_inbox WHERE id = ?)",
                Boolean.class,
                inboxId))) {
            throw ApiException.notFound("Webhook inbox event not found");
        }
        throw ApiException.conflict(
                "WEBHOOK_NOT_DEAD_LETTERED",
                "Only dead-lettered webhook events can be replayed or dismissed");
    }

    private PreviousState lockUnreviewedConflict(long inboxId) {
        List<PreviousState> states = jdbcTemplate.query("""
                SELECT attempts, conflict_count, last_error_code
                  FROM provider_webhook_inbox
                 WHERE id = ?
                   AND conflict_count > 0
                   AND conflict_reviewed_at IS NULL
                 FOR UPDATE
                """,
                (rs, rowNum) -> new PreviousState(
                        rs.getInt("attempts"),
                        rs.getInt("conflict_count"),
                        rs.getString("last_error_code")),
                inboxId);
        if (!states.isEmpty()) {
            return states.get(0);
        }

        if (!Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM provider_webhook_inbox WHERE id = ?)",
                Boolean.class,
                inboxId))) {
            throw ApiException.notFound("Webhook inbox event not found");
        }
        throw ApiException.conflict(
                "WEBHOOK_CONFLICT_NOT_REVIEWABLE",
                "Only unreviewed webhook payload conflicts can be reviewed");
    }

    private void recordAction(
            long inboxId,
            long actorUserId,
            String action,
            AdminReviewDispositionRequest request,
            PreviousState previous) {
        jdbcTemplate.update("""
                INSERT INTO provider_webhook_admin_events (
                    provider_webhook_inbox_id, actor_user_id, action, reason,
                    evidence_reference, previous_error_code, previous_attempts,
                    previous_conflict_count
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                inboxId,
                actorUserId,
                action,
                request.reason().trim(),
                request.evidenceReference().trim(),
                previous.errorCode(),
                previous.attempts(),
                previous.conflictCount());
    }

    private void ensureInboxExists(long inboxId) {
        Boolean exists = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM provider_webhook_inbox WHERE id = ?)
                """, Boolean.class, inboxId);
        if (!Boolean.TRUE.equals(exists)) {
            throw ApiException.notFound("Webhook inbox event not found");
        }
    }

    private static void requireUpdated(int updated, String code) {
        if (updated != 1) {
            throw ApiException.conflict(code, "Webhook event state changed before the admin action completed");
        }
    }

    private static ProviderWebhookDeadLetterResponse mapDeadLetter(ResultSet rs, int rowNum)
            throws SQLException {
        return new ProviderWebhookDeadLetterResponse(
                rs.getLong("id"),
                rs.getString("provider_event_id"),
                rs.getString("event_type"),
                rs.getInt("attempts"),
                rs.getInt("conflict_count"),
                rs.getString("last_error_code"),
                rs.getObject("received_at", java.time.OffsetDateTime.class),
                rs.getObject("last_error_at", java.time.OffsetDateTime.class));
    }

    private static ProviderWebhookAdminEventResponse mapEvent(ResultSet rs, int rowNum)
            throws SQLException {
        return new ProviderWebhookAdminEventResponse(
                rs.getLong("id"),
                rs.getLong("provider_webhook_inbox_id"),
                rs.getLong("actor_user_id"),
                rs.getString("action"),
                rs.getString("reason"),
                rs.getString("evidence_reference"),
                rs.getString("previous_error_code"),
                rs.getInt("previous_attempts"),
                rs.getInt("previous_conflict_count"),
                rs.getObject("created_at", java.time.OffsetDateTime.class));
    }

    private static ProviderWebhookConflictResponse mapConflict(ResultSet rs, int rowNum)
            throws SQLException {
        return new ProviderWebhookConflictResponse(
                rs.getLong("id"),
                rs.getString("provider_event_id"),
                rs.getString("event_type"),
                rs.getInt("conflict_count"),
                rs.getString("payload_sha256"),
                rs.getString("last_conflict_payload_sha256"),
                rs.getObject("received_at", java.time.OffsetDateTime.class),
                rs.getObject("last_conflict_at", java.time.OffsetDateTime.class));
    }

    private record PreviousState(int attempts, int conflictCount, String errorCode) {
    }
}
