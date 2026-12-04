package com.neobank.admin.service;

import com.neobank.admin.dto.AdminReviewDecisionRequest;
import com.neobank.admin.dto.TopupCaptureRepairEventResponse;
import com.neobank.admin.dto.TopupCaptureRepairRequest;
import com.neobank.admin.dto.TopupCaptureRepairResponse;
import com.neobank.common.exception.ApiException;
import com.neobank.topup.persistence.TopupCaptureRepairPersistence;
import com.neobank.topup.persistence.TopupCaptureRepairPersistence.TopupCaptureRepairEventRecord;
import com.neobank.topup.persistence.TopupCaptureRepairPersistence.TopupCaptureRepairRequestRecord;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import com.neobank.topup.service.CapturedTopupPostingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
public class TopupCaptureRepairAdminService {

    private static final Logger log = LoggerFactory.getLogger(TopupCaptureRepairAdminService.class);

    private final TopupCaptureRepairPersistence persistence;
    private final RazorpayGateway razorpayGateway;
    private final CapturedTopupPostingService capturedTopupPostingService;

    public TopupCaptureRepairAdminService(
            TopupCaptureRepairPersistence persistence,
            RazorpayGateway razorpayGateway,
            CapturedTopupPostingService capturedTopupPostingService) {
        this.persistence = persistence;
        this.razorpayGateway = razorpayGateway;
        this.capturedTopupPostingService = capturedTopupPostingService;
    }

    public TopupCaptureRepairResponse createRequest(
            UUID intentId,
            long makerUserId,
            TopupCaptureRepairRequest request) {
        return toResponse(persistence.create(
                intentId,
                makerUserId,
                request.paymentId(),
                request.reason(),
                request.evidenceReference()));
    }

    public List<TopupCaptureRepairResponse> listRequests(String status, Long beforeId, int limit) {
        return persistence.listRequests(status, beforeId, limit).stream()
                .map(TopupCaptureRepairAdminService::toResponse)
                .toList();
    }

    public List<TopupCaptureRepairEventResponse> listEvents(long requestId) {
        return persistence.listEvents(requestId).stream()
                .map(TopupCaptureRepairAdminService::toResponse)
                .toList();
    }

    public TopupCaptureRepairResponse approve(
            long requestId,
            long checkerUserId,
            AdminReviewDecisionRequest decision) {
        TopupCaptureRepairRequestRecord request = persistence.findRequest(requestId);
        ensurePendingAndSeparate(request, checkerUserId);
        if (!razorpayGateway.isEnabled()) {
            throw ApiException.serviceUnavailable(
                    "RAZORPAY_DISABLED",
                    "Razorpay must be configured before a captured payment can be repaired");
        }

        RazorpayGateway.Payment payment;
        try {
            payment = razorpayGateway.fetchPayment(request.paymentId());
        } catch (RazorpayGatewayException ex) {
            log.warn("Razorpay payment verification failed during top-up capture repair", ex);
            throw ApiException.badGateway(
                    "RAZORPAY_PAYMENT_VERIFICATION_FAILED",
                    "Razorpay could not verify the payment; no wallet or journal changes were made");
        }

        if (!request.paymentId().equals(payment.id())
                || !request.orderId().equals(payment.orderId())
                || request.amountPaise() != payment.amountPaise()
                || !request.currency().equals(payment.currency())
                || !"captured".equals(payment.status())
                || !payment.captured()) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_PROVIDER_EVIDENCE_MISMATCH",
                    "Razorpay payment does not match the maker's request; no wallet or journal changes were made");
        }

        capturedTopupPostingService.approveReviewRepair(
                requestId, checkerUserId, decision.reason(), payment);
        return persistence.findRequest(requestId);
    }

    public TopupCaptureRepairResponse reject(
            long requestId,
            long checkerUserId,
            AdminReviewDecisionRequest decision) {
        persistence.reject(requestId, checkerUserId, decision.reason());
        return persistence.findRequest(requestId);
    }

    private static void ensurePendingAndSeparate(
            TopupCaptureRepairRequestRecord request,
            long checkerUserId) {
        if (!"PENDING".equals(request.status())) {
            throw ApiException.conflict(
                    "TOPUP_REPAIR_NOT_PENDING",
                    "Capture repair request has already been reviewed");
        }
        if (request.makerUserId() == checkerUserId) {
            throw ApiException.forbidden("Maker cannot review their own capture repair request");
        }
    }

    private static TopupCaptureRepairResponse toResponse(TopupCaptureRepairRequestRecord request) {
        return new TopupCaptureRepairResponse(
                request.id(),
                request.intentId(),
                request.paymentId(),
                request.orderId(),
                request.amountPaise(),
                request.currency(),
                request.status(),
                request.makerUserId(),
                request.makerReason(),
                request.makerEvidenceReference(),
                request.checkerUserId(),
                request.checkerReason(),
                request.resultingJournalTransactionId(),
                request.createdAt(),
                request.reviewedAt(),
                request.appliedAt());
    }

    private static TopupCaptureRepairEventResponse toResponse(TopupCaptureRepairEventRecord event) {
        return new TopupCaptureRepairEventResponse(
                event.id(),
                event.requestId(),
                event.actorUserId(),
                event.action(),
                event.reason(),
                event.evidenceReference(),
                event.resultingJournalTransactionId(),
                event.createdAt());
    }
}
