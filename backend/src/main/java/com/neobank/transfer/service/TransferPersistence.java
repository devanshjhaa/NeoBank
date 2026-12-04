package com.neobank.transfer.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;

@Repository
public class TransferPersistence {

    private final JdbcTemplate jdbcTemplate;

    public TransferPersistence(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Reservation reserve(
            Long senderId,
            Long receiverId,
            BigDecimal amount,
            String idempotencyKey,
            String requestHash) {
        List<Long> insertedIds = jdbcTemplate.query("""
                INSERT INTO transactions (
                    sender_id, receiver_id, amount, status, idempotency_key, request_hash
                )
                VALUES (?, ?, ?, 'INIT', ?, ?)
                ON CONFLICT (sender_id, idempotency_key) DO NOTHING
                RETURNING id
                """, (rs, rowNum) -> rs.getLong("id"),
                senderId, receiverId, amount, idempotencyKey, requestHash);

        if (!insertedIds.isEmpty()) {
            return new Reservation(insertedIds.get(0), true);
        }

        return jdbcTemplate.queryForObject("""
                SELECT id, request_hash, sender_id, receiver_id, amount, status
                  FROM transactions
                 WHERE sender_id = ? AND idempotency_key = ?
                """, (rs, rowNum) -> new Reservation(
                rs.getLong("id"),
                false,
                rs.getString("request_hash"),
                rs.getLong("sender_id"),
                rs.getLong("receiver_id"),
                rs.getBigDecimal("amount"),
                rs.getString("status")), senderId, idempotencyKey);
    }

    public record Reservation(
            Long transactionId,
            boolean created,
            String requestHash,
            Long senderId,
            Long receiverId,
            BigDecimal amount,
            String status) {

        private Reservation(Long transactionId, boolean created) {
            this(transactionId, created, null, null, null, null, null);
        }
    }
}
