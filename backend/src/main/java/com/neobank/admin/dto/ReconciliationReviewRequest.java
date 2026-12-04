package com.neobank.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ReconciliationReviewRequest(
        @NotBlank @Size(min = 10, max = 2000) String reason) {
}
