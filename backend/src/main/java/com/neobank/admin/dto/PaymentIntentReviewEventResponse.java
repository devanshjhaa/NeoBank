package com.neobank.admin.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record PaymentIntentReviewEventResponse(
        long id,
        UUID intentId,
        Long actorUserId,
        String action,
        String reason,
        String evidenceReference,
        OffsetDateTime createdAt) {
}
