package com.neobank.admin.dto;

import java.time.OffsetDateTime;

public record ProviderWebhookAdminEventResponse(
        long id,
        long inboxId,
        long actorUserId,
        String action,
        String reason,
        String evidenceReference,
        String previousErrorCode,
        int previousAttempts,
        int previousConflictCount,
        OffsetDateTime createdAt) {
}
