package com.neobank.admin.dto;

import java.math.BigDecimal;
import java.time.Instant;

public record ReconciliationActionEventResponse(
        long id,
        String eventType,
        long actorUserId,
        String reason,
        String evidenceReference,
        BigDecimal walletBalance,
        BigDecimal projectionBalance,
        BigDecimal journalBalance,
        Instant createdAt) {
}
