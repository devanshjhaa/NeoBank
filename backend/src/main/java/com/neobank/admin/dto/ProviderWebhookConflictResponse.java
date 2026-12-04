package com.neobank.admin.dto;

import java.time.OffsetDateTime;

public record ProviderWebhookConflictResponse(
        long id,
        String eventId,
        String eventType,
        int conflictCount,
        String originalPayloadSha256,
        String latestConflictPayloadSha256,
        OffsetDateTime receivedAt,
        OffsetDateTime lastConflictAt) {
}
