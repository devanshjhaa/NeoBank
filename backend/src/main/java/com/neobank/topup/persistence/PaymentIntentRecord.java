package com.neobank.topup.persistence;

import java.time.Instant;
import java.util.UUID;

public record PaymentIntentRecord(
        UUID id,
        Long userId,
        long amountPaise,
        String currency,
        String status,
        String idempotencyKey,
        String requestHash,
        Instant createdAt,
        String providerOrderId,
        String providerOrderStatus,
        String reviewReason) {
}
