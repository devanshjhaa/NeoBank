package com.neobank.admin.service;

import com.neobank.admin.dto.OutboxAdminEventResponse;
import com.neobank.admin.dto.OutboxDeadLetterResponse;
import com.neobank.admin.dto.OutboxReplayRequest;
import com.neobank.common.exception.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Service
public class OutboxAdminService {

    private final JdbcTemplate jdbcTemplate;

    public OutboxAdminService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public List<OutboxDeadLetterResponse> listDeadLetters(Long beforeId, int limit) {
        return jdbcTemplate.query("""
                SELECT id, event_id, event_type, attempt_count, replay_count,
                       last_error_code, created_at, last_error_at
                  FROM outbox_events
                 WHERE status = 'DEAD_LETTER'
                   AND (CAST(? AS BIGINT) IS NULL OR id < ?)
                 ORDER BY id DESC
                 LIMIT ?
                """, OutboxAdminService::mapDeadLetter, beforeId, beforeId, limit);
    }

    @Transactional(readOnly = true)
    public List<OutboxAdminEventResponse> listEvents(UUID eventId) {
        ensureEventExists(eventId);
        return jdbcTemplate.query("""
                SELECT id, event_id, actor_user_id, action, reason,
                       previous_error_code, previous_attempt_count, created_at
                  FROM outbox_admin_events
                 WHERE event_id = ?
                 ORDER BY created_at, id
                """, OutboxAdminService::mapAdminEvent, eventId);
    }

    @Transactional
    public void replay(UUID eventId, long actorUserId, OutboxReplayRequest request) {
        ReplaySnapshot snapshot = jdbcTemplate.query("""
                SELECT last_error_code, attempt_count
                  FROM outbox_events
                 WHERE event_id = ? AND status = 'DEAD_LETTER'
                 FOR UPDATE
                """,
                (rs, rowNum) -> new ReplaySnapshot(
                        rs.getString("last_error_code"),
                        rs.getInt("attempt_count")),
                eventId).stream().findFirst().orElseThrow(() -> ApiException.conflict(
                "OUTBOX_EVENT_NOT_REPLAYABLE",
                "Only dead-lettered outbox events can be replayed"));

        int updated = jdbcTemplate.update("""
                UPDATE outbox_events
                   SET status = 'PENDING',
                       attempt_count = 0,
                       retry_count = 0,
                       replay_count = replay_count + 1,
                       next_attempt_at = now(),
                       last_error_code = NULL,
                       last_error_at = NULL
                 WHERE event_id = ? AND status = 'DEAD_LETTER'
                """, eventId);
        if (updated != 1) {
            throw ApiException.conflict(
                    "OUTBOX_EVENT_NOT_REPLAYABLE",
                    "Only dead-lettered outbox events can be replayed");
        }

        jdbcTemplate.update("""
                INSERT INTO outbox_admin_events (
                    event_id, actor_user_id, action, reason,
                    previous_error_code, previous_attempt_count
                )
                VALUES (?, ?, 'REPLAY_REQUESTED', ?, ?, ?)
                """,
                eventId,
                actorUserId,
                request.reason().trim(),
                snapshot.errorCode(),
                snapshot.attemptCount());
    }

    private void ensureEventExists(UUID eventId) {
        Boolean exists = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_events WHERE event_id = ?)
                """, Boolean.class, eventId);
        if (!Boolean.TRUE.equals(exists)) {
            throw ApiException.notFound("Outbox event not found");
        }
    }

    private static OutboxDeadLetterResponse mapDeadLetter(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxDeadLetterResponse(
                rs.getLong("id"),
                rs.getObject("event_id", UUID.class),
                rs.getString("event_type"),
                rs.getInt("attempt_count"),
                rs.getInt("replay_count"),
                rs.getString("last_error_code"),
                rs.getObject("created_at", java.time.OffsetDateTime.class),
                rs.getObject("last_error_at", java.time.OffsetDateTime.class));
    }

    private static OutboxAdminEventResponse mapAdminEvent(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxAdminEventResponse(
                rs.getLong("id"),
                rs.getObject("event_id", UUID.class),
                rs.getLong("actor_user_id"),
                rs.getString("action"),
                rs.getString("reason"),
                rs.getString("previous_error_code"),
                rs.getInt("previous_attempt_count"),
                rs.getObject("created_at", java.time.OffsetDateTime.class));
    }

    private record ReplaySnapshot(String errorCode, int attemptCount) {
    }
}
