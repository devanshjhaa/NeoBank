package com.neobank.admin.dto;

import java.time.OffsetDateTime;

public record ProviderWebhookDeadLetterResponse(
        long id,
        String eventId,
        String eventType,
        int attempts,
        int conflictCount,
        String lastErrorCode,
        OffsetDateTime receivedAt,
        OffsetDateTime lastErrorAt) {
}
