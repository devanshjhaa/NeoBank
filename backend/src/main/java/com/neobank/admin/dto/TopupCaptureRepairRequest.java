package com.neobank.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record TopupCaptureRepairRequest(
        @NotBlank @Size(max = 128) String paymentId,
        @NotBlank @Size(min = 10, max = 2000) String reason,
        @NotBlank @Size(min = 3, max = 1000) String evidenceReference) {
}
