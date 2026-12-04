package com.neobank.admin.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record OutboxDeadLetterResponse(
        long id,
        UUID eventId,
        String eventType,
        int attemptCount,
        int replayCount,
        String lastErrorCode,
        OffsetDateTime createdAt,
        OffsetDateTime lastErrorAt) {
}
