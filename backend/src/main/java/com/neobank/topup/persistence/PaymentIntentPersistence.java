package com.neobank.topup.persistence;

import com.neobank.common.exception.ApiException;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGateway.RecoveredOrder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PaymentIntentPersistence {

    private static final String INTENT_SELECT = """
            SELECT pi.id, pi.user_id, pi.amount_paise, pi.currency, pi.status,
                   pi.idempotency_key, pi.request_hash, pi.created_at,
                   po.provider_order_id, po.provider_status AS provider_order_status,
                   pi.review_reason
              FROM payment_intents pi
              LEFT JOIN provider_orders po ON po.payment_intent_id = pi.id
            """;

    private static final RowMapper<PaymentIntentRecord> INTENT_ROW_MAPPER =
            PaymentIntentPersistence::mapIntent;

    private final JdbcTemplate jdbcTemplate;

    public PaymentIntentPersistence(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public Reservation reserve(
            UUID id,
            Long userId,
            long amountPaise,
            String currency,
            String idempotencyKey,
            String requestHash) {
        Optional<PaymentIntentRecord> existing = findByUserAndKey(userId, idempotencyKey);
        if (existing.isPresent()) {
            return new Reservation(existing.get(), false);
        }

        jdbcTemplate.update("""
                INSERT INTO payment_intents (
                    id, user_id, amount_paise, currency, status, idempotency_key, request_hash
                )
                VALUES (?, ?, ?, ?, 'ORDER_CREATING', ?, ?)
                """, id, userId, amountPaise, currency, idempotencyKey, requestHash);

        return new Reservation(findById(id, userId).orElseThrow(), true);
    }

    public Optional<PaymentIntentRecord> findByUserAndKey(Long userId, String idempotencyKey) {
        return firstIntent(jdbcTemplate.query(
                INTENT_SELECT + " WHERE pi.user_id = ? AND pi.idempotency_key = ?",
                INTENT_ROW_MAPPER, userId, idempotencyKey));
    }

    public Optional<PaymentIntentRecord> findById(UUID id, Long userId) {
        return firstIntent(jdbcTemplate.query(
                INTENT_SELECT + " WHERE pi.id = ? AND pi.user_id = ?",
                INTENT_ROW_MAPPER, id, userId));
    }

    public Optional<PaymentIntentRecord> findByProviderOrderId(String providerOrderId) {
        return firstIntent(jdbcTemplate.query(
                INTENT_SELECT + " WHERE po.provider_order_id = ?",
                INTENT_ROW_MAPPER, providerOrderId));
    }

    @Transactional
    public List<OrderRecoveryCandidate> claimUnknownOrderRecoveryBatch(
            int limit,
            String leaseOwner,
            Duration leaseDuration) {
        if (limit < 1 || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("Order recovery claim limit and lease duration must be positive");
        }

        return jdbcTemplate.query("""
                WITH candidates AS (
                    SELECT id
                      FROM payment_intents
                     WHERE status = 'ORDER_UNKNOWN'
                       AND order_recovery_next_at <= now()
                       AND (order_recovery_lease_until IS NULL
                            OR order_recovery_lease_until <= now())
                     ORDER BY order_recovery_next_at, id
                     FOR UPDATE SKIP LOCKED
                     LIMIT ?
                )
                UPDATE payment_intents pi
                   SET order_recovery_attempts = pi.order_recovery_attempts + 1,
                       order_recovery_lease_owner = ?,
                       order_recovery_lease_until = now() + (? * INTERVAL '1 second'),
                       updated_at = now()
                  FROM candidates
                 WHERE pi.id = candidates.id
                RETURNING pi.id, pi.user_id, pi.amount_paise, pi.currency, pi.status,
                          pi.idempotency_key, pi.request_hash, pi.created_at,
                          NULL::text AS provider_order_id, NULL::text AS provider_order_status,
                          pi.review_reason, pi.order_recovery_attempts,
                          pi.order_recovery_lease_owner
                """,
                (rs, rowNum) -> new OrderRecoveryCandidate(
                        mapIntent(rs, rowNum),
                        rs.getInt("order_recovery_attempts"),
                        rs.getString("order_recovery_lease_owner")),
                limit,
                leaseOwner,
                leaseDuration.toSeconds());
    }

    @Transactional
    public void scheduleUnknownOrderRecovery(
            UUID intentId,
            String leaseOwner,
            long delaySeconds,
            String errorCode) {
        if (delaySeconds < 1) {
            throw new IllegalArgumentException("Order recovery delay must be positive");
        }
        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET order_recovery_next_at = now() + (? * INTERVAL '1 second'),
                       order_recovery_lease_owner = NULL,
                       order_recovery_lease_until = NULL,
                       order_recovery_last_checked_at = now(),
                       order_recovery_last_error_code = ?,
                       updated_at = now()
                 WHERE id = ?
                   AND status = 'ORDER_UNKNOWN'
                   AND order_recovery_lease_owner = ?
                """, delaySeconds, errorCode, intentId, leaseOwner);
        requireOrderRecoveryLease(updated);
    }

    @Transactional
    public void markUnknownOrderReviewRequired(
            UUID intentId,
            String leaseOwner,
            String errorCode,
            String reason) {
        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'REVIEW_REQUIRED',
                       review_reason = ?,
                       order_recovery_lease_owner = NULL,
                       order_recovery_lease_until = NULL,
                       order_recovery_last_checked_at = now(),
                       order_recovery_last_error_code = ?,
                       updated_at = now()
                 WHERE id = ?
                   AND status = 'ORDER_UNKNOWN'
                   AND order_recovery_lease_owner = ?
                """, reason, errorCode, intentId, leaseOwner);
        requireOrderRecoveryLease(updated);
        ensureReviewEventOpen(intentId, reason);
    }

    @Transactional
    public PaymentIntentRecord recoverUnknownOrder(
            OrderRecoveryCandidate candidate,
            RecoveredOrder order,
            String receipt) {
        PaymentIntentRecord intent = candidate.intent();
        List<UUID> locked = jdbcTemplate.query("""
                SELECT id
                  FROM payment_intents
                 WHERE id = ?
                   AND status = 'ORDER_UNKNOWN'
                   AND order_recovery_lease_owner = ?
                 FOR UPDATE
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                intent.id(),
                candidate.leaseOwner());
        if (locked.isEmpty()) {
            throw ApiException.conflict(
                    "TOPUP_ORDER_STATE_CHANGED",
                    "Top-up order changed before recovery could be recorded");
        }
        if (!receipt.equals(order.receipt())
                || order.amountPaise() != intent.amountPaise()
                || !intent.currency().equals(order.currency())) {
            throw ApiException.conflict(
                    "TOPUP_ORDER_MISMATCH",
                    "Recovered provider order does not match the stored top-up intent");
        }

        int inserted = jdbcTemplate.update("""
                INSERT INTO provider_orders (
                    payment_intent_id, provider, provider_order_id, amount_paise,
                    currency, receipt, provider_status
                )
                VALUES (?, 'RAZORPAY', ?, ?, ?, ?, ?)
                """, intent.id(), order.id(), order.amountPaise(), order.currency(), receipt, order.status());
        if (inserted != 1) {
            throw new IllegalStateException("Recovered Razorpay order was not persisted");
        }

        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'ORDER_CREATED',
                       review_reason = NULL,
                       order_recovery_lease_owner = NULL,
                       order_recovery_lease_until = NULL,
                       order_recovery_last_checked_at = now(),
                       order_recovery_last_error_code = NULL,
                       updated_at = now()
                 WHERE id = ?
                   AND status = 'ORDER_UNKNOWN'
                   AND order_recovery_lease_owner = ?
                """, intent.id(), candidate.leaseOwner());
        requireOrderRecoveryLease(updated);
        return findById(intent.id(), intent.userId()).orElseThrow();
    }

    @Transactional
    public List<ReconciliationCandidate> claimReconciliationBatch(
            int limit,
            String leaseOwner,
            Duration leaseDuration) {
        if (limit < 1 || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("Reconciliation claim limit and lease duration must be positive");
        }

        return jdbcTemplate.query("""
                WITH candidates AS (
                    SELECT po.id
                      FROM provider_orders po
                      JOIN payment_intents pi ON pi.id = po.payment_intent_id
                     WHERE pi.status IN ('ORDER_CREATED', 'CAPTURED_PENDING_POSTING')
                       AND po.reconciliation_next_at <= now()
                       AND (po.reconciliation_lease_until IS NULL
                            OR po.reconciliation_lease_until <= now())
                     ORDER BY po.reconciliation_next_at, po.id
                     FOR UPDATE OF po SKIP LOCKED
                     LIMIT ?
                ),
                claimed AS (
                    UPDATE provider_orders po
                       SET reconciliation_attempts = po.reconciliation_attempts + 1,
                           reconciliation_lease_owner = ?,
                           reconciliation_lease_until = now() + (? * INTERVAL '1 second'),
                           updated_at = now()
                      FROM candidates
                     WHERE po.id = candidates.id
                    RETURNING po.id AS provider_order_row_id,
                              po.payment_intent_id,
                              po.provider_order_id,
                              po.reconciliation_attempts,
                              po.reconciliation_lease_owner
                )
                SELECT pi.id, pi.user_id, pi.amount_paise, pi.currency, pi.status,
                       pi.idempotency_key, pi.request_hash, pi.created_at,
                       claimed.provider_order_id,
                       po.provider_status AS provider_order_status,
                       pi.review_reason,
                       claimed.reconciliation_attempts,
                       claimed.reconciliation_lease_owner
                  FROM claimed
                  JOIN payment_intents pi ON pi.id = claimed.payment_intent_id
                  JOIN provider_orders po ON po.id = claimed.provider_order_row_id
                 ORDER BY claimed.provider_order_row_id
                """,
                (rs, rowNum) -> new ReconciliationCandidate(
                        mapIntent(rs, rowNum),
                        rs.getInt("reconciliation_attempts"),
                        rs.getString("reconciliation_lease_owner")),
                limit,
                leaseOwner,
                leaseDuration.toSeconds());
    }

    @Transactional
    public void scheduleNextReconciliation(
            UUID intentId,
            String leaseOwner,
            long delaySeconds,
            String errorCode) {
        if (delaySeconds < 1) {
            throw new IllegalArgumentException("Reconciliation delay must be positive");
        }
        int updated = jdbcTemplate.update("""
                UPDATE provider_orders
                   SET reconciliation_next_at = now() + (? * INTERVAL '1 second'),
                       reconciliation_lease_owner = NULL,
                       reconciliation_lease_until = NULL,
                       reconciliation_last_checked_at = now(),
                       reconciliation_last_error_code = ?,
                       updated_at = now()
                 WHERE payment_intent_id = ?
                   AND reconciliation_lease_owner = ?
                """, delaySeconds, errorCode, intentId, leaseOwner);
        if (updated != 1) {
            throw new IllegalStateException("Top-up reconciliation lease was lost before state update");
        }
    }

    @Transactional
    public void markOrderCreated(UUID intentId, RazorpayGateway.Order order, String receipt) {
        int updated = jdbcTemplate.update("""
                INSERT INTO provider_orders (
                    payment_intent_id, provider, provider_order_id, amount_paise,
                    currency, receipt, provider_status
                )
                VALUES (?, 'RAZORPAY', ?, ?, ?, ?, ?)
                """, intentId, order.id(), order.amountPaise(), order.currency(), receipt, order.status());

        if (updated != 1) {
            throw new IllegalStateException("Razorpay order was not persisted");
        }

        updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'ORDER_CREATED', updated_at = now()
                 WHERE id = ? AND status = 'ORDER_CREATING'
                """, intentId);
        if (updated != 1) {
            throw ApiException.conflict("TOPUP_STATE_CHANGED", "Top-up intent changed while creating its order");
        }
    }

    @Transactional
    public void markOrderUnknown(UUID intentId) {
        jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'ORDER_UNKNOWN', updated_at = now()
                 WHERE id = ? AND status = 'ORDER_CREATING'
                """, intentId);
    }

    @Transactional
    public void markReviewRequired(UUID intentId, String reason) {
        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'REVIEW_REQUIRED', review_reason = ?, updated_at = now()
                 WHERE id = ?
                """, reason, intentId);
        if (updated == 1) {
            ensureReviewEventOpen(intentId, reason);
        }
    }

    private void ensureReviewEventOpen(UUID intentId, String reason) {
        List<ReviewEventState> latestEvents = jdbcTemplate.query("""
                SELECT action, reason
                  FROM payment_intent_review_events
                 WHERE payment_intent_id = ?
                 ORDER BY id DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> new ReviewEventState(
                        rs.getString("action"),
                        rs.getString("reason")),
                intentId);

        if (latestEvents.isEmpty()
                || "DISMISSED_WITH_REASON".equals(latestEvents.get(0).action())) {
            insertReviewEvent(intentId, "OPENED", reason);
            return;
        }

        if (!Objects.equals(latestEvents.get(0).reason(), reason)) {
            insertReviewEvent(intentId, "REASON_UPDATED", reason);
        }
    }

    private void insertReviewEvent(UUID intentId, String action, String reason) {
        jdbcTemplate.update("""
                INSERT INTO payment_intent_review_events (payment_intent_id, action, reason)
                VALUES (?, ?, ?)
                """, intentId, action, reason);
    }

    @Transactional
    public PaymentIntentRecord recordCapturedPayment(
            PaymentIntentRecord intent,
            RazorpayGateway.Payment payment,
            boolean checkoutSignatureVerified) {
        jdbcTemplate.queryForObject(
                "SELECT id FROM payment_intents WHERE id = ? FOR UPDATE",
                UUID.class,
                intent.id());

        Optional<AttemptRecord> existingAttempt = findAttempt(payment.id());
        if (existingAttempt.isPresent()) {
            AttemptRecord existing = existingAttempt.get();
            if (existing.intentId().equals(intent.id())
                    && ("CAPTURED".equals(existing.status())
                    || "REVIEW_REQUIRED".equals(existing.status()))) {
                return findById(intent.id(), intent.userId()).orElseThrow();
            }
            markReviewRequired(intent.id(), "Provider payment ID is already associated with another intent");
            return findById(intent.id(), intent.userId()).orElseThrow();
        }

        PaymentIntentRecord lockedIntent = findById(intent.id(), intent.userId()).orElseThrow();
        if (!"ORDER_CREATED".equals(lockedIntent.status())
                && !"CAPTURED_PENDING_POSTING".equals(lockedIntent.status())
                && !"CAPTURED_POSTED".equals(lockedIntent.status())) {
            throw ApiException.conflict("TOPUP_STATE_CHANGED", "Top-up is not in a verifiable state");
        }

        boolean firstCapture = "ORDER_CREATED".equals(lockedIntent.status());
        int inserted = jdbcTemplate.update("""
                INSERT INTO payment_attempts (
                    payment_intent_id, provider_order_id, provider_payment_id,
                    amount_paise, currency, attempt_status, provider_status,
                    checkout_signature_verified, provider_status_checked_at, captured_at
                )
                SELECT ?, po.id, ?, ?, ?, 'CAPTURED', ?, ?, now(), now()
                  FROM provider_orders po
                 WHERE po.payment_intent_id = ?
                """, intent.id(), payment.id(), payment.amountPaise(), payment.currency(),
                payment.status(), checkoutSignatureVerified, intent.id());

        if (inserted != 1) {
            throw new IllegalStateException("Verified payment attempt could not be persisted");
        }

        String nextStatus = firstCapture ? "CAPTURED_PENDING_POSTING" : "REVIEW_REQUIRED";
        String reviewReason = "REVIEW_REQUIRED".equals(nextStatus)
                ? "More than one captured payment exists for this intent"
                : null;
        if (!firstCapture) {
            jdbcTemplate.update("""
                    UPDATE payment_attempts
                       SET attempt_status = 'REVIEW_REQUIRED'
                     WHERE provider_payment_id = ?
                    """, payment.id());
        }
        jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = ?, review_reason = ?, updated_at = now()
                 WHERE id = ?
                """, nextStatus, reviewReason, intent.id());
        if ("REVIEW_REQUIRED".equals(nextStatus)) {
            ensureReviewEventOpen(intent.id(), reviewReason);
        }

        return findById(intent.id(), intent.userId()).orElseThrow();
    }

    @Transactional
    public void markCapturedPosted(UUID intentId) {
        int updated = jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'CAPTURED_POSTED', review_reason = NULL, updated_at = now()
                 WHERE id = ? AND status = 'CAPTURED_PENDING_POSTING'
                """, intentId);
        if (updated != 1) {
            throw ApiException.conflict(
                    "TOPUP_STATE_CHANGED",
                    "Captured top-up changed before its journal posting completed");
        }
    }

    private Optional<AttemptRecord> findAttempt(String paymentId) {
        return firstAttempt(jdbcTemplate.query("""
                SELECT payment_intent_id, attempt_status
                  FROM payment_attempts
                 WHERE provider_payment_id = ?
                """, (rs, rowNum) -> new AttemptRecord(
                rs.getObject("payment_intent_id", UUID.class),
                rs.getString("attempt_status")), paymentId));
    }

    private static Optional<PaymentIntentRecord> firstIntent(List<PaymentIntentRecord> records) {
        return records.stream().findFirst();
    }

    private static Optional<AttemptRecord> firstAttempt(List<AttemptRecord> records) {
        return records.stream().findFirst();
    }

    private static void requireOrderRecoveryLease(int updated) {
        if (updated != 1) {
            throw new IllegalStateException("Unknown-order recovery lease was lost before state update");
        }
    }

    private static PaymentIntentRecord mapIntent(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentIntentRecord(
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
                rs.getString("review_reason"));
    }

    private record AttemptRecord(UUID intentId, String status) {
    }

    private record ReviewEventState(String action, String reason) {
    }

    public record ReconciliationCandidate(
            PaymentIntentRecord intent,
            int attempts,
            String leaseOwner) {
    }

    public record OrderRecoveryCandidate(
            PaymentIntentRecord intent,
            int attempts,
            String leaseOwner) {
    }

    public record Reservation(PaymentIntentRecord intent, boolean created) {
    }
}
