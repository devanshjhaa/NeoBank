package com.neobank.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ReconciliationActionRequest(
        @NotBlank @Size(min = 10, max = 2000) String reason,
        @NotBlank @Size(max = 512) String evidenceReference) {
}
