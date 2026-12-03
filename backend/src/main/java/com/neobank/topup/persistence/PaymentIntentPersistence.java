package com.neobank.topup.persistence;

import com.neobank.common.exception.ApiException;
import com.neobank.topup.provider.RazorpayGateway;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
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
        jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = 'REVIEW_REQUIRED', review_reason = ?, updated_at = now()
                 WHERE id = ?
                """, reason, intentId);
    }

    @Transactional
    public PaymentIntentRecord recordCapturedPayment(
            PaymentIntentRecord intent,
            RazorpayGateway.Payment payment) {
        jdbcTemplate.queryForObject(
                "SELECT id FROM payment_intents WHERE id = ? FOR UPDATE",
                UUID.class,
                intent.id());

        Optional<AttemptRecord> existingAttempt = findAttempt(payment.id());
        if (existingAttempt.isPresent()) {
            AttemptRecord existing = existingAttempt.get();
            if (existing.intentId().equals(intent.id())
                    && "CAPTURED".equals(existing.status())) {
                return findById(intent.id(), intent.userId()).orElseThrow();
            }
            markReviewRequired(intent.id(), "Provider payment ID is already associated with another intent");
            return findById(intent.id(), intent.userId()).orElseThrow();
        }

        PaymentIntentRecord lockedIntent = findById(intent.id(), intent.userId()).orElseThrow();
        if (!"ORDER_CREATED".equals(lockedIntent.status())
                && !"CAPTURED_PENDING_POSTING".equals(lockedIntent.status())) {
            throw ApiException.conflict("TOPUP_STATE_CHANGED", "Top-up is not in a verifiable state");
        }

        int inserted = jdbcTemplate.update("""
                INSERT INTO payment_attempts (
                    payment_intent_id, provider_order_id, provider_payment_id,
                    amount_paise, currency, attempt_status, provider_status,
                    checkout_signature_verified, provider_status_checked_at, captured_at
                )
                SELECT ?, po.id, ?, ?, ?, 'CAPTURED', ?, true, now(), now()
                  FROM provider_orders po
                 WHERE po.payment_intent_id = ?
                """, intent.id(), payment.id(), payment.amountPaise(), payment.currency(),
                payment.status(), intent.id());

        if (inserted != 1) {
            throw new IllegalStateException("Verified payment attempt could not be persisted");
        }

        String nextStatus = "ORDER_CREATED".equals(lockedIntent.status())
                ? "CAPTURED_PENDING_POSTING"
                : "REVIEW_REQUIRED";
        String reviewReason = "REVIEW_REQUIRED".equals(nextStatus)
                ? "More than one captured payment exists for this intent"
                : null;
        jdbcTemplate.update("""
                UPDATE payment_intents
                   SET status = ?, review_reason = ?, updated_at = now()
                 WHERE id = ?
                """, nextStatus, reviewReason, intent.id());

        return findById(intent.id(), intent.userId()).orElseThrow();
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

    public record Reservation(PaymentIntentRecord intent, boolean created) {
    }
}
