package com.neobank.topup.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record CreateTopupRequest(
        @NotNull @Positive Long amountPaise,
        @NotBlank @Pattern(regexp = "INR") String currency) {
}
