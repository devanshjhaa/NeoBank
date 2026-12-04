package com.neobank.admin.dto;

import java.math.BigDecimal;
import java.time.Instant;

public record ReconciliationCaseResponse(
        long id,
        String caseKey,
        String caseType,
        Long walletId,
        BigDecimal walletBalance,
        BigDecimal projectionBalance,
        BigDecimal journalBalance,
        BigDecimal totalDebits,
        BigDecimal totalCredits,
        Long unbalancedTransactions,
        String status,
        long occurrenceCount,
        Instant firstDetectedAt,
        Instant lastDetectedAt) {
}
