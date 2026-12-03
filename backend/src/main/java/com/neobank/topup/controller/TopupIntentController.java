package com.neobank.topup.controller;

import com.neobank.auth.security.AuthPrincipal;
import com.neobank.topup.dto.CreateTopupRequest;
import com.neobank.topup.dto.TopupOrderResponse;
import com.neobank.topup.dto.TopupStatusResponse;
import com.neobank.topup.dto.VerifyTopupRequest;
import com.neobank.topup.service.TopupService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/topups")
@PreAuthorize("hasRole('USER')")
public class TopupIntentController {

    private final TopupService topupService;

    public TopupIntentController(TopupService topupService) {
        this.topupService = topupService;
    }

    @PostMapping
    public ResponseEntity<TopupOrderResponse> createOrder(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateTopupRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(topupService.createOrder(principal.getUserId(), idempotencyKey, request));
    }

    @GetMapping("/{intentId}")
    public TopupStatusResponse getStatus(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID intentId) {
        return topupService.getStatus(principal.getUserId(), intentId);
    }

    @PostMapping("/{intentId}/verify")
    public ResponseEntity<TopupStatusResponse> verifyCheckout(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID intentId,
            @Valid @RequestBody VerifyTopupRequest request) {
        return ResponseEntity.accepted()
                .body(topupService.verifyCheckout(principal.getUserId(), intentId, request));
    }
}
