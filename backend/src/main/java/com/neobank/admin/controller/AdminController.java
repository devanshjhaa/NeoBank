package com.neobank.admin.controller;

import com.neobank.admin.dto.ReconciliationActionEventResponse;
import com.neobank.admin.dto.ReconciliationActionRequest;
import com.neobank.admin.dto.ReconciliationActionResponse;
import com.neobank.admin.dto.ReconciliationCaseResponse;
import com.neobank.admin.dto.ReconciliationReviewRequest;
import com.neobank.admin.dto.OutboxAdminEventResponse;
import com.neobank.admin.dto.OutboxDeadLetterResponse;
import com.neobank.admin.dto.OutboxReplayRequest;
import com.neobank.admin.dto.AdminReviewDispositionRequest;
import com.neobank.admin.dto.AdminReviewDecisionRequest;
import com.neobank.admin.dto.PaymentIntentReviewCaseResponse;
import com.neobank.admin.dto.PaymentIntentReviewEventResponse;
import com.neobank.admin.dto.TopupCaptureRepairEventResponse;
import com.neobank.admin.dto.TopupCaptureRepairRequest;
import com.neobank.admin.dto.TopupCaptureRepairResponse;
import com.neobank.admin.dto.ProviderWebhookAdminEventResponse;
import com.neobank.admin.dto.ProviderWebhookConflictResponse;
import com.neobank.admin.dto.ProviderWebhookDeadLetterResponse;
import com.neobank.admin.dto.UserSummary;
import com.neobank.admin.dto.WalletSummary;
import com.neobank.admin.service.ReconciliationAdminService;
import com.neobank.admin.service.AdminService;
import com.neobank.admin.service.OutboxAdminService;
import com.neobank.admin.service.PaymentIntentReviewAdminService;
import com.neobank.admin.service.ProviderWebhookAdminService;
import com.neobank.admin.service.TopupCaptureRepairAdminService;
import com.neobank.auth.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final AdminService adminService;
    private final ReconciliationAdminService reconciliationAdminService;
    private final OutboxAdminService outboxAdminService;
    private final PaymentIntentReviewAdminService paymentIntentReviewAdminService;
    private final ProviderWebhookAdminService providerWebhookAdminService;
    private final TopupCaptureRepairAdminService topupCaptureRepairAdminService;

    public AdminController(
            AdminService adminService,
            ReconciliationAdminService reconciliationAdminService,
            OutboxAdminService outboxAdminService,
            PaymentIntentReviewAdminService paymentIntentReviewAdminService,
            ProviderWebhookAdminService providerWebhookAdminService,
            TopupCaptureRepairAdminService topupCaptureRepairAdminService) {
        this.adminService = adminService;
        this.reconciliationAdminService = reconciliationAdminService;
        this.outboxAdminService = outboxAdminService;
        this.paymentIntentReviewAdminService = paymentIntentReviewAdminService;
        this.providerWebhookAdminService = providerWebhookAdminService;
        this.topupCaptureRepairAdminService = topupCaptureRepairAdminService;
    }

    @GetMapping("/users")
    public List<UserSummary> users() {
        return adminService.listUsers();
    }

    @GetMapping("/wallets")
    public List<WalletSummary> wallets() {
        return adminService.listWallets();
    }

    @PostMapping("/wallets/{id}/freeze")
    public void freeze(@PathVariable Long id) {
        adminService.freezeWallet(id);
    }

    @PostMapping("/wallets/{id}/unfreeze")
    public void unfreeze(@PathVariable Long id) {
        adminService.unfreezeWallet(id);
    }

    @GetMapping("/reconciliation/cases")
    public List<ReconciliationCaseResponse> reconciliationCases(
            @RequestParam(required = false) String status) {
        return reconciliationAdminService.listCases(status);
    }

    @GetMapping("/reconciliation/cases/{caseId}")
    public ReconciliationCaseResponse reconciliationCase(@PathVariable long caseId) {
        return reconciliationAdminService.getCase(caseId);
    }

    @GetMapping("/reconciliation/cases/{caseId}/actions")
    public List<ReconciliationActionResponse> reconciliationActions(@PathVariable long caseId) {
        return reconciliationAdminService.listActions(caseId);
    }

    @GetMapping("/reconciliation/actions/{actionId}/events")
    public List<ReconciliationActionEventResponse> reconciliationActionEvents(@PathVariable long actionId) {
        return reconciliationAdminService.listActionEvents(actionId);
    }

    @PostMapping("/reconciliation/cases/{caseId}/projection-rebuild-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ReconciliationActionResponse requestProjectionRebuild(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long caseId,
            @Valid @RequestBody ReconciliationActionRequest request) {
        return reconciliationAdminService.requestProjectionRebuild(
                caseId, principal.getUserId(), request);
    }

    @PostMapping("/reconciliation/actions/{actionId}/approve")
    public ReconciliationActionResponse approveReconciliationAction(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long actionId,
            @Valid @RequestBody ReconciliationReviewRequest request) {
        return reconciliationAdminService.approve(actionId, principal.getUserId(), request);
    }

    @PostMapping("/reconciliation/actions/{actionId}/reject")
    public ReconciliationActionResponse rejectReconciliationAction(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long actionId,
            @Valid @RequestBody ReconciliationReviewRequest request) {
        return reconciliationAdminService.reject(actionId, principal.getUserId(), request);
    }

    @GetMapping("/outbox/dead-letters")
    public List<OutboxDeadLetterResponse> outboxDeadLetters(
            @RequestParam(required = false) @Min(1) Long beforeId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return outboxAdminService.listDeadLetters(beforeId, limit);
    }

    @GetMapping("/outbox/{eventId}/events")
    public List<OutboxAdminEventResponse> outboxEvents(@PathVariable UUID eventId) {
        return outboxAdminService.listEvents(eventId);
    }

    @PostMapping("/outbox/{eventId}/replay")
    public void replayOutboxEvent(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID eventId,
            @Valid @RequestBody OutboxReplayRequest request) {
        outboxAdminService.replay(eventId, principal.getUserId(), request);
    }

    @GetMapping("/topups/review-required")
    public List<PaymentIntentReviewCaseResponse> topupReviewRequired(
            @RequestParam(required = false) UUID beforeIntentId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return paymentIntentReviewAdminService.listOpenCases(beforeIntentId, limit);
    }

    @GetMapping("/topups/review/{intentId}/events")
    public List<PaymentIntentReviewEventResponse> topupReviewEvents(@PathVariable UUID intentId) {
        return paymentIntentReviewAdminService.listEvents(intentId);
    }

    @PostMapping("/topups/review/{intentId}/dismiss")
    public void dismissTopupReview(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID intentId,
            @Valid @RequestBody AdminReviewDispositionRequest request) {
        paymentIntentReviewAdminService.dismiss(intentId, principal.getUserId(), request);
    }

    @GetMapping("/topups/capture-repairs")
    public List<TopupCaptureRepairResponse> topupCaptureRepairs(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @Min(1) Long beforeId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return topupCaptureRepairAdminService.listRequests(status, beforeId, limit);
    }

    @GetMapping("/topups/capture-repairs/{requestId}/events")
    public List<TopupCaptureRepairEventResponse> topupCaptureRepairEvents(@PathVariable long requestId) {
        return topupCaptureRepairAdminService.listEvents(requestId);
    }

    @PostMapping("/topups/review/{intentId}/capture-repair-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TopupCaptureRepairResponse requestTopupCaptureRepair(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID intentId,
            @Valid @RequestBody TopupCaptureRepairRequest request) {
        return topupCaptureRepairAdminService.createRequest(
                intentId, principal.getUserId(), request);
    }

    @PostMapping("/topups/capture-repairs/{requestId}/approve")
    public TopupCaptureRepairResponse approveTopupCaptureRepair(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long requestId,
            @Valid @RequestBody AdminReviewDecisionRequest request) {
        return topupCaptureRepairAdminService.approve(
                requestId, principal.getUserId(), request);
    }

    @PostMapping("/topups/capture-repairs/{requestId}/reject")
    public TopupCaptureRepairResponse rejectTopupCaptureRepair(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long requestId,
            @Valid @RequestBody AdminReviewDecisionRequest request) {
        return topupCaptureRepairAdminService.reject(
                requestId, principal.getUserId(), request);
    }

    @GetMapping("/webhooks/dead-letters")
    public List<ProviderWebhookDeadLetterResponse> webhookDeadLetters(
            @RequestParam(required = false) @Min(1) Long beforeId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return providerWebhookAdminService.listDeadLetters(beforeId, limit);
    }

    @GetMapping("/webhooks/conflicts")
    public List<ProviderWebhookConflictResponse> webhookConflicts(
            @RequestParam(required = false) @Min(1) Long beforeId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return providerWebhookAdminService.listUnreviewedConflicts(beforeId, limit);
    }

    @GetMapping("/webhooks/inbox/{inboxId}/events")
    public List<ProviderWebhookAdminEventResponse> webhookAdminEvents(@PathVariable long inboxId) {
        return providerWebhookAdminService.listEvents(inboxId);
    }

    @PostMapping("/webhooks/inbox/{inboxId}/replay")
    public void replayWebhook(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long inboxId,
            @Valid @RequestBody AdminReviewDispositionRequest request) {
        providerWebhookAdminService.replay(inboxId, principal.getUserId(), request);
    }

    @PostMapping("/webhooks/inbox/{inboxId}/dismiss")
    public void dismissWebhook(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long inboxId,
            @Valid @RequestBody AdminReviewDispositionRequest request) {
        providerWebhookAdminService.dismiss(inboxId, principal.getUserId(), request);
    }

    @PostMapping("/webhooks/inbox/{inboxId}/review-conflict")
    public void reviewWebhookConflict(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long inboxId,
            @Valid @RequestBody AdminReviewDispositionRequest request) {
        providerWebhookAdminService.reviewConflict(inboxId, principal.getUserId(), request);
    }
}
