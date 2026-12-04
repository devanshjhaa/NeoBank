package com.neobank.admin.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record OutboxAdminEventResponse(
        long id,
        UUID eventId,
        long actorUserId,
        String action,
        String reason,
        String previousErrorCode,
        int previousAttemptCount,
        OffsetDateTime createdAt) {
}
