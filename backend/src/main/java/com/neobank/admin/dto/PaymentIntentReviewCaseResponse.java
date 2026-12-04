package com.neobank.admin.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record PaymentIntentReviewCaseResponse(
        UUID intentId,
        long amountPaise,
        String currency,
        String status,
        String reviewReason,
        String providerOrderId,
        OffsetDateTime intentCreatedAt,
        OffsetDateTime reviewUpdatedAt) {
}
