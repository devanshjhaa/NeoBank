package com.neobank.topup.persistence;

import com.neobank.common.exception.ApiException;
import com.neobank.topup.provider.RazorpayGateway;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Repository
public class TopupCaptureRepairPersistence {

    private static final String REQUEST_SELECT = """
            SELECT id, payment_intent_id, provider_payment_id, provider_order_id,
                   expected_amount_paise, expected_currency, status, maker_user_id,
                   maker_reason, maker_evidence_reference, checker_user_id, checker_reason,
                   resulting_journal_transaction_id, created_at, reviewed_at, applied_at
              FROM topup_capture_repair_requests
            """;

    private static final String INTENT_SELECT = """
            SELECT pi.id, pi.user_id, pi.amount_paise, pi.currency, pi.status,
                   pi.idempotency_key, pi.request_hash, pi.created_at,
                   po.provider_order_id, po.provider_status AS provider_order_status,
                   pi.review_reason
              FROM payment_intents pi
              LEFT JOIN provider_orders po ON po.payment_intent_id = pi.id
            """;

    private final JdbcTemplate jdbcTemplate;

    public TopupCaptureRepairPersistence(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public TopupCaptureRepairRequestRecord create(
            UUID intentId,
            long makerUserId,
            String paymentId,
            String reason,
            String evidenceReference) {
        IntentSnapshot intent = jdbcTemplate.query(
                        """
                                SELECT pi.id, pi.amount_paise, pi.currency, pi.status, po.provider_order_id
                                  FROM payment_intents pi
                                  LEFT JOIN provider_orders po ON po.payment_intent_id = pi.id
                                 WHERE pi.id = ?
                                 FOR UPDATE OF pi
                                """,
                        rs -> rs.next()
                                ? new IntentSnapshot(
                                        rs.getObject("id", UUID.class),
                                        rs.getLong("amount_paise"),
                                        rs.getString("currency").trim(),
                                        rs.getString("status"),
                                        rs.getString("provider_order_id"))
                                : null,
                        intentId);
        if (intent == null) {
            throw ApiException.notFound("Top-up intent not found");
        }
        if (!"REVIEW_REQUIRED".equals(intent.status())) {
            throw ApiException.conflict(
                    "TOPUP_NOT_IN_REVIEW",
                    "Capture repair can only be requested for a top-up in review");
        }
        if (intent.providerOrderId() == null) {
            throw ApiException.conflict(
                    "TOPUP_ORDER_MISSING",
                    "Capture repair requires a stored provider order");
        }
        ensureNoPaymentAttempts(intentId);
        ensurePaymentUnused(paymentId);
        ensureNoCaptureJournal(paymentId);

        Long requestId;
        try {
            requestId = jdbcTemplate.queryForObject("""
                    INSERT INTO topup_capture_repair_requests (
                        payment_intent_id, provider_payment_id, provider_order_id,
                        expected_amount_paise, expected_currency, status,
                        maker_user_id, maker_reason, maker_evidence_reference
                    )
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)
                    RETURNING id
                    """,
                    Long.class,
                    intentId,
                    paymentId,
                    intent.providerOrderId(),
                    intent.amountPaise(),
                    intent.currency(),
                    makerUserId,
                    reason,
                    evidenceReference);
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_ALREADY_PENDING",
                    "A capture repair request already exists for this intent or provider payment");
        }
        jdbcTemplate.update("""
                INSERT INTO topup_capture_repair_events (
                    request_id, actor_user_id, action, reason, evidence_reference
                )
                VALUES (?, ?, 'REQUESTED', ?, ?)
                """, requestId, makerUserId, reason, evidenceReference);
        return findRequest(requestId);
    }

    public TopupCaptureRepairRequestRecord findRequest(long requestId) {
        return jdbcTemplate.query(
                        REQUEST_SELECT + " WHERE id = ?",
                        TopupCaptureRepairPersistence::mapRequest,
                        requestId)
                .stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Capture repair request not found"));
    }

    public List<TopupCaptureRepairRequestRecord> listRequests(String status, Long beforeId, int limit) {
        if (status != null
                && !"PENDING".equals(status)
                && !"APPROVED".equals(status)
                && !"REJECTED".equals(status)) {
            throw ApiException.badRequest("INVALID_REPAIR_STATUS", "Repair request status is invalid");
        }

        StringBuilder sql = new StringBuilder(REQUEST_SELECT).append(" WHERE true");
        List<Object> arguments = new ArrayList<>();
        if (status != null) {
            sql.append(" AND status = ?");
            arguments.add(status);
        }
        if (beforeId != null) {
            sql.append(" AND id < ?");
            arguments.add(beforeId);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        arguments.add(limit);
        return jdbcTemplate.query(
                sql.toString(),
                TopupCaptureRepairPersistence::mapRequest,
                arguments.toArray());
    }

    public List<TopupCaptureRepairEventRecord> listEvents(long requestId) {
        if (jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM topup_capture_repair_requests WHERE id = ?",
                Integer.class,
                requestId) == 0) {
            throw ApiException.notFound("Capture repair request not found");
        }
        return jdbcTemplate.query("""
                SELECT id, request_id, actor_user_id, action, reason,
                       evidence_reference, resulting_journal_transaction_id, created_at
                  FROM topup_capture_repair_events
                 WHERE request_id = ?
                 ORDER BY id
                """,
                (rs, rowNum) -> new TopupCaptureRepairEventRecord(
                        rs.getLong("id"),
                        rs.getLong("request_id"),
                        rs.getLong("actor_user_id"),
                        rs.getString("action"),
                        rs.getString("reason"),
                        rs.getString("evidence_reference"),
                        (Long) rs.getObject("resulting_journal_transaction_id"),
                        rs.getObject("created_at", OffsetDateTime.class)),
                requestId);
    }

    @Transactional
    public void reject(long requestId, long checkerUserId, String reason) {
        TopupCaptureRepairRequestRecord request = lockRequest(requestId);
        ensurePendingAndSeparate(request, checkerUserId);
        int updated = jdbcTemplate.update("""
                UPDATE topup_capture_repair_requests
                   SET status = 'REJECTED', checker_user_id = ?, checker_reason = ?,
                       reviewed_at = now()
                 WHERE id = ? AND status = 'PENDING'
                """, checkerUserId, reason, requestId);
        if (updated != 1) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_NOT_PENDING",
                    "Capture repair request has already been reviewed");
        }
        jdbcTemplate.update("""
                INSERT INTO topup_capture_repair_events (
                    request_id, actor_user_id, action, reason, evidence_reference
                )
                VALUES (?, ?, 'REJECTED', ?, ?)
                """, requestId, checkerUserId, reason, request.makerEvidenceReference());
    }

    @Transactional
    public PaymentIntentRecord recordCaptureForRepair(
            long requestId,
            long checkerUserId,
            RazorpayGateway.Payment payment) {
        TopupCaptureRepairRequestRecord request = lockRequest(requestId);
        ensurePendingAndSeparate(request, checkerUserId);

        List<PaymentIntentRecord> intents = jdbcTemplate.query(
                INTENT_SELECT + " WHERE pi.id = ? FOR UPDATE OF pi",
                (rs, rowNum) -> new PaymentIntentRecord(
                        rs.getObject("id", UUID.class),
                        rs.getLong("user_id"),
                        rs.getLong("amount_paise"),
                        rs.getString("currency").trim(),
                        rs.getString("status"),
                        rs.getString("idempotency_key"),
                        rs.getString("request_hash").trim(),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("provider_order_id"),
                        rs.getString("provider_order_status"),
                        rs.getString("review_reason")),
                request.intentId());
        PaymentIntentRecord intent = intents.stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Top-up intent not found"));

        if (!"REVIEW_REQUIRED".equals(intent.status())
                || !request.orderId().equals(intent.providerOrderId())
                || request.amountPaise() != intent.amountPaise()
                || !request.currency().equals(intent.currency())
                || !request.paymentId().equals(payment.id())
                || !request.orderId().equals(payment.orderId())
                || request.amountPaise() != payment.amountPaise()
                || !request.currency().equals(payment.currency())
                || !"captured".equals(payment.status())
                || !payment.captured()) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_SNAPSHOT_CHANGED",
                    "Top-up or provider payment no longer matches the maker's repair request");
        }

        ensureNoPaymentAttempts(intent.id());
        ensurePaymentUnused(payment.id());
        ensureNoCaptureJournal(payment.id());

        int inserted;
        try {
            inserted = jdbcTemplate.update("""
                    INSERT INTO payment_attempts (
                        payment_intent_id, provider_order_id, provider_payment_id,
                        amount_paise, currency, attempt_status, provider_status,
                        checkout_signature_verified, provider_status_checked_at, captured_at
                    )
                    SELECT ?, po.id, ?, ?, ?, 'CAPTURED', 'captured', FALSE, now(), now()
                      FROM provider_orders po
                     WHERE po.payment_intent_id = ? AND po.provider_order_id = ?
                    """,
                    intent.id(),
                    payment.id(),
                    payment.amountPaise(),
                    payment.currency(),
                    intent.id(),
                    request.orderId());
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict(
                    "TOPUP_PAYMENT_ALREADY_RECORDED",
                    "Provider payment is already associated with a payment attempt");
        }
        if (inserted != 1) {
            throw ApiException.conflict(
                    "TOPUP_ORDER_CHANGED",
                    "Stored provider order could not be matched to the repair request");
        }

        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'CAPTURED_PENDING_POSTING', review_reason = NULL, updated_at = now()
                 WHERE id = ? AND status = 'REVIEW_REQUIRED'
                """, intent.id());
        if (updated != 1) {
            throw ApiException.conflict(
                    "TOPUP_STATE_CHANGED",
                    "Top-up changed before the captured payment could be posted");
        }

        return new PaymentIntentRecord(
                intent.id(),
                intent.userId(),
                intent.amountPaise(),
                intent.currency(),
                "CAPTURED_PENDING_POSTING",
                intent.idempotencyKey(),
                intent.requestHash(),
                intent.createdAt(),
                intent.providerOrderId(),
                intent.providerOrderStatus(),
                null);
    }

    @Transactional
    public void markApproved(long requestId, long checkerUserId, String checkerReason, long journalId) {
        TopupCaptureRepairRequestRecord request = lockRequest(requestId);
        ensurePendingAndSeparate(request, checkerUserId);
        int updated = jdbcTemplate.update("""
                UPDATE topup_capture_repair_requests
                   SET status = 'APPROVED', checker_user_id = ?, checker_reason = ?,
                       resulting_journal_transaction_id = ?, reviewed_at = now(), applied_at = now()
                 WHERE id = ? AND status = 'PENDING'
                """, checkerUserId, checkerReason, journalId, requestId);
        if (updated != 1) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_NOT_PENDING",
                    "Capture repair request has already been reviewed");
        }
        jdbcTemplate.update("""
                INSERT INTO topup_capture_repair_events (
                    request_id, actor_user_id, action, reason,
                    evidence_reference, resulting_journal_transaction_id
                )
                VALUES (?, ?, 'APPROVED', ?, ?, ?)
                """,
                requestId,
                checkerUserId,
                checkerReason,
                request.makerEvidenceReference(),
                journalId);
    }

    public long findCaptureJournalId(String paymentId) {
        List<Long> journalIds = jdbcTemplate.query(
                """
                        SELECT id
                          FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE' AND source_id = ?
                        """,
                (rs, rowNum) -> rs.getLong("id"),
                paymentId);
        if (journalIds.size() != 1) {
            throw new IllegalStateException("Captured top-up journal transaction was not uniquely persisted");
        }
        return journalIds.get(0);
    }

    private TopupCaptureRepairRequestRecord lockRequest(long requestId) {
        return jdbcTemplate.query(
                        REQUEST_SELECT + " WHERE id = ? FOR UPDATE",
                        TopupCaptureRepairPersistence::mapRequest,
                        requestId)
                .stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Capture repair request not found"));
    }

    private static void ensurePendingAndSeparate(
            TopupCaptureRepairRequestRecord request,
            long checkerUserId) {
        if (!"PENDING".equals(request.status())) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_NOT_PENDING",
                    "Capture repair request has already been reviewed");
        }
        if (request.makerUserId() == checkerUserId) {
            throw ApiException.forbidden("Maker cannot review their own capture repair request");
        }
    }

    private void ensureNoPaymentAttempts(UUID intentId) {
        if (jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_attempts WHERE payment_intent_id = ?",
                Integer.class,
                intentId) > 0) {
            throw ApiException.conflict(
                    "TOPUP_ALREADY_HAS_PAYMENT_ATTEMPTS",
                    "Capture repair is limited to intents with no recorded payment attempts");
        }
    }

    private void ensurePaymentUnused(String paymentId) {
        if (jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_attempts WHERE provider_payment_id = ?",
                Integer.class,
                paymentId) > 0) {
            throw ApiException.conflict(
                    "TOPUP_PAYMENT_ALREADY_RECORDED",
                    "Provider payment is already associated with a payment attempt");
        }
    }

    private void ensureNoCaptureJournal(String paymentId) {
        if (jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM journal_transactions
                 WHERE source_type = 'RAZORPAY_CAPTURE' AND source_id = ?
                """, Integer.class, paymentId) > 0) {
            throw ApiException.conflict(
                    "TOPUP_CAPTURE_ALREADY_POSTED",
                    "Provider payment already has a captured-top-up journal transaction");
        }
    }

    private static TopupCaptureRepairRequestRecord mapRequest(ResultSet rs, int rowNum)
            throws SQLException {
        return new TopupCaptureRepairRequestRecord(
                rs.getLong("id"),
                rs.getObject("payment_intent_id", UUID.class),
                rs.getString("provider_payment_id"),
                rs.getString("provider_order_id"),
                rs.getLong("expected_amount_paise"),
                rs.getString("expected_currency").trim(),
                rs.getString("status"),
                rs.getLong("maker_user_id"),
                rs.getString("maker_reason"),
                rs.getString("maker_evidence_reference"),
                (Long) rs.getObject("checker_user_id"),
                rs.getString("checker_reason"),
                (Long) rs.getObject("resulting_journal_transaction_id"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("reviewed_at", OffsetDateTime.class),
                rs.getObject("applied_at", OffsetDateTime.class));
    }

    private record IntentSnapshot(
            UUID id,
            long amountPaise,
            String currency,
            String status,
            String providerOrderId) {
    }

    public record TopupCaptureRepairRequestRecord(
            long id,
            UUID intentId,
            String paymentId,
            String orderId,
            long amountPaise,
            String currency,
            String status,
            long makerUserId,
            String makerReason,
            String makerEvidenceReference,
            Long checkerUserId,
            String checkerReason,
            Long resultingJournalTransactionId,
            OffsetDateTime createdAt,
            OffsetDateTime reviewedAt,
            OffsetDateTime appliedAt) {
    }

    public record TopupCaptureRepairEventRecord(
            long id,
            long requestId,
            long actorUserId,
            String action,
            String reason,
            String evidenceReference,
            Long resultingJournalTransactionId,
            OffsetDateTime createdAt) {
    }
}
