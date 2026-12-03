package com.neobank.topup.dto;

import java.time.Instant;
import java.util.UUID;

public record TopupStatusResponse(
        UUID topupIntentId,
        long amountPaise,
        String currency,
        String status,
        String razorpayOrderId,
        Instant createdAt) {
}
