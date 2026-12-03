package com.neobank.topup.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record VerifyTopupRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_]{5,64}") String paymentId,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_]{5,64}") String orderId,
        @NotBlank @Pattern(regexp = "[0-9a-fA-F]{64}") String signature) {
}
