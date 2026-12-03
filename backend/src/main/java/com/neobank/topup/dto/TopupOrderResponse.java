package com.neobank.topup.dto;

import java.time.Instant;
import java.util.UUID;

public record TopupOrderResponse(
        UUID topupIntentId,
        long amountPaise,
        String currency,
        String status,
        String razorpayOrderId,
        String razorpayKeyId,
        Instant createdAt) {
}
