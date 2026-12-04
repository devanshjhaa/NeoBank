package com.neobank.admin.dto;

import java.time.OffsetDateTime;

public record TopupCaptureRepairEventResponse(
        long id,
        long requestId,
        long actorUserId,
        String action,
        String reason,
        String evidenceReference,
        Long resultingJournalTransactionId,
        OffsetDateTime createdAt) {
}
