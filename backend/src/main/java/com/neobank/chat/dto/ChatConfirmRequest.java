package com.neobank.chat.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record ChatConfirmRequest(
        @NotBlank String action,
        @NotNull @Valid ChatResponse.ActionParams params
) {}
