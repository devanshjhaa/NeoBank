package com.neobank.admin.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record TopupCaptureRepairResponse(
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
