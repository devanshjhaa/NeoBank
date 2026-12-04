package com.neobank.admin.service;

import com.neobank.admin.dto.AdminReviewDispositionRequest;
import com.neobank.admin.dto.PaymentIntentReviewCaseResponse;
import com.neobank.admin.dto.PaymentIntentReviewEventResponse;
import com.neobank.common.exception.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Service
public class PaymentIntentReviewAdminService {

    private final JdbcTemplate jdbcTemplate;

    public PaymentIntentReviewAdminService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public List<PaymentIntentReviewCaseResponse> listOpenCases(UUID beforeIntentId, int limit) {
        return jdbcTemplate.query("""
                SELECT pi.id, pi.amount_paise, pi.currency, pi.status, pi.review_reason,
                       po.provider_order_id, pi.created_at, latest.created_at AS review_updated_at
                  FROM payment_intents pi
                  LEFT JOIN provider_orders po ON po.payment_intent_id = pi.id
                  LEFT JOIN LATERAL (
                      SELECT action, created_at
                        FROM payment_intent_review_events
                       WHERE payment_intent_id = pi.id
                       ORDER BY id DESC
                       LIMIT 1
                  ) latest ON true
                 WHERE pi.status = 'REVIEW_REQUIRED'
                   AND latest.action IS DISTINCT FROM 'DISMISSED_WITH_REASON'
                   AND (CAST(? AS UUID) IS NULL OR pi.id < ?)
                 ORDER BY pi.id DESC
                 LIMIT ?
                """,
                PaymentIntentReviewAdminService::mapCase,
                beforeIntentId,
                beforeIntentId,
                limit);
    }

    @Transactional(readOnly = true)
    public List<PaymentIntentReviewEventResponse> listEvents(UUID intentId) {
        ensureIntentExists(intentId);
        return jdbcTemplate.query("""
                SELECT id, payment_intent_id, actor_user_id, action, reason,
                       evidence_reference, created_at
                  FROM payment_intent_review_events
                 WHERE payment_intent_id = ?
                 ORDER BY id
                """, PaymentIntentReviewAdminService::mapEvent, intentId);
    }

    @Transactional
    public void dismiss(
            UUID intentId,
            long actorUserId,
            AdminReviewDispositionRequest request) {
        List<IntentReviewState> states = jdbcTemplate.query("""
                SELECT status, review_reason
                  FROM payment_intents
                 WHERE id = ?
                 FOR UPDATE
                """,
                (rs, rowNum) -> new IntentReviewState(
                        rs.getString("status"),
                        rs.getString("review_reason")),
                intentId);
        if (states.isEmpty()) {
            throw ApiException.notFound("Top-up intent not found");
        }

        IntentReviewState state = states.get(0);
        if (!"REVIEW_REQUIRED".equals(state.status())) {
            throw ApiException.conflict(
                    "TOPUP_NOT_REVIEW_REQUIRED",
                    "Only top-up intents requiring review can be dismissed");
        }

        List<String> latestActions = jdbcTemplate.query("""
                SELECT action
                  FROM payment_intent_review_events
                 WHERE payment_intent_id = ?
                 ORDER BY id DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> rs.getString("action"),
                intentId);
        if (latestActions.isEmpty()) {
            insertSystemEvent(intentId, "OPENED", reviewReason(state.reviewReason()));
        } else if ("DISMISSED_WITH_REASON".equals(latestActions.get(0))) {
            throw ApiException.conflict(
                    "TOPUP_REVIEW_ALREADY_DISMISSED",
                    "The current top-up review case has already been dismissed");
        }

        jdbcTemplate.update("""
                INSERT INTO payment_intent_review_events (
                    payment_intent_id, action, actor_user_id, reason, evidence_reference
                )
                VALUES (?, 'DISMISSED_WITH_REASON', ?, ?, ?)
                """,
                intentId,
                actorUserId,
                request.reason().trim(),
                request.evidenceReference().trim());
    }

    private void insertSystemEvent(UUID intentId, String action, String reason) {
        jdbcTemplate.update("""
                INSERT INTO payment_intent_review_events (payment_intent_id, action, reason)
                VALUES (?, ?, ?)
                """, intentId, action, reason);
    }

    private void ensureIntentExists(UUID intentId) {
        Boolean exists = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payment_intents WHERE id = ?)
                """, Boolean.class, intentId);
        if (!Boolean.TRUE.equals(exists)) {
            throw ApiException.notFound("Top-up intent not found");
        }
    }

    private static PaymentIntentReviewCaseResponse mapCase(ResultSet rs, int rowNum)
            throws SQLException {
        return new PaymentIntentReviewCaseResponse(
                rs.getObject("id", UUID.class),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getString("review_reason"),
                rs.getString("provider_order_id"),
                rs.getObject("created_at", java.time.OffsetDateTime.class),
                rs.getObject("review_updated_at", java.time.OffsetDateTime.class));
    }

    private static PaymentIntentReviewEventResponse mapEvent(ResultSet rs, int rowNum)
            throws SQLException {
        return new PaymentIntentReviewEventResponse(
                rs.getLong("id"),
                rs.getObject("payment_intent_id", UUID.class),
                rs.getObject("actor_user_id", Long.class),
                rs.getString("action"),
                rs.getString("reason"),
                rs.getString("evidence_reference"),
                rs.getObject("created_at", java.time.OffsetDateTime.class));
    }

    private static String reviewReason(String reviewReason) {
        return reviewReason == null || reviewReason.isBlank()
                ? "Review reason was not recorded before this review workflow"
                : reviewReason;
    }

    private record IntentReviewState(String status, String reviewReason) {
    }
}
