package com.neobank.chat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ChatResponse(
        String reply,
        String action,
        ActionParams actionParams,
        boolean requiresConfirmation
) {
    public record ActionParams(
            @NotNull Long receiverId,
            @NotBlank String amount,
            Long bankAccountId,
            @NotBlank @Size(max = 128) String idempotencyKey
    ) {}

    public static ChatResponse text(String reply) {
        return new ChatResponse(reply, null, null, false);
    }

    public static ChatResponse withConfirmation(String reply, String action, ActionParams params) {
        return new ChatResponse(reply, action, params, true);
    }
}
