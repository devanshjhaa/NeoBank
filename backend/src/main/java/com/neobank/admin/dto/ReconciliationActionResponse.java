package com.neobank.admin.dto;

import java.math.BigDecimal;
import java.time.Instant;

public record ReconciliationActionResponse(
        long id,
        long caseId,
        String actionType,
        String status,
        long makerUserId,
        Long checkerUserId,
        String makerReason,
        String makerEvidenceReference,
        String checkerReason,
        BigDecimal walletBalanceBefore,
        BigDecimal projectionBalanceBefore,
        BigDecimal journalBalanceBefore,
        BigDecimal projectionBalanceAfter,
        Instant createdAt,
        Instant reviewedAt,
        Instant appliedAt) {
}
