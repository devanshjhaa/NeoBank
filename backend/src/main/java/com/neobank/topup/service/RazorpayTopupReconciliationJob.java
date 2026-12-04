package com.neobank.topup.service;

import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.persistence.PaymentIntentPersistence.ReconciliationCandidate;
import com.neobank.topup.persistence.PaymentIntentRecord;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

@Component
public class RazorpayTopupReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(RazorpayTopupReconciliationJob.class);
    private static final long BASE_RETRY_DELAY_SECONDS = 30;
    private static final long MAX_RETRY_DELAY_SECONDS = 3600;

    private final PaymentIntentPersistence persistence;
    private final RazorpayGateway razorpay;
    private final CapturedTopupPostingService capturedTopupPostingService;
    private final int batchSize;
    private final Duration leaseDuration;

    public RazorpayTopupReconciliationJob(
            PaymentIntentPersistence persistence,
            RazorpayGateway razorpay,
            CapturedTopupPostingService capturedTopupPostingService,
            @Value("${razorpay.reconciliation.batch-size:20}") int batchSize,
            @Value("${razorpay.reconciliation.lease-seconds:120}") long leaseSeconds) {
        this.persistence = persistence;
        this.razorpay = razorpay;
        this.capturedTopupPostingService = capturedTopupPostingService;
        this.batchSize = batchSize;
        this.leaseDuration = Duration.ofSeconds(leaseSeconds);
        if (batchSize < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("Reconciliation batch size and lease duration must be positive");
        }
    }

    @Scheduled(fixedDelayString = "${razorpay.reconciliation.poll-interval-ms:30000}")
    public void reconcileBatch() {
        if (!razorpay.isEnabled()) {
            return;
        }

        String leaseOwner = UUID.randomUUID().toString();
        var candidates = persistence.claimReconciliationBatch(batchSize, leaseOwner, leaseDuration);
        for (ReconciliationCandidate candidate : candidates) {
            reconcile(candidate);
        }
    }

    private void reconcile(ReconciliationCandidate candidate) {
        String errorCode = null;
        try {
            for (RazorpayGateway.Payment payment :
                    razorpay.fetchPaymentsForOrder(candidate.intent().providerOrderId())) {
                if (!"captured".equals(payment.status()) && !payment.captured()) {
                    continue;
                }

                PaymentIntentRecord currentIntent = persistence.findById(
                                candidate.intent().id(), candidate.intent().userId())
                        .orElseThrow(() -> new IllegalStateException(
                                "Claimed top-up intent disappeared during reconciliation"));
                if ("REVIEW_REQUIRED".equals(currentIntent.status())) {
                    errorCode = "CAPTURE_REQUIRES_REVIEW";
                    break;
                }
                if (!"ORDER_CREATED".equals(currentIntent.status())
                        && !"CAPTURED_PENDING_POSTING".equals(currentIntent.status())
                        && !"CAPTURED_POSTED".equals(currentIntent.status())) {
                    break;
                }

                PaymentIntentRecord updated = capturedTopupPostingService.recordVerifiedCapture(
                        currentIntent, payment, false);
                if ("REVIEW_REQUIRED".equals(updated.status())) {
                    errorCode = "CAPTURE_REQUIRES_REVIEW";
                    break;
                }
            }
        } catch (RazorpayGatewayException ex) {
            errorCode = "PROVIDER_STATUS_UNAVAILABLE";
            log.warn("Razorpay top-up reconciliation deferred intentId={} errorCode={}",
                    candidate.intent().id(), errorCode, ex);
        }

        long delaySeconds = retryDelaySeconds(candidate.attempts());
        persistence.scheduleNextReconciliation(
                candidate.intent().id(), candidate.leaseOwner(), delaySeconds, errorCode);
        if ("CAPTURE_REQUIRES_REVIEW".equals(errorCode)) {
            log.warn("Razorpay top-up reconciliation requires review intentId={}", candidate.intent().id());
        }
    }

    private static long retryDelaySeconds(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 7);
        return Math.min(MAX_RETRY_DELAY_SECONDS, BASE_RETRY_DELAY_SECONDS << exponent);
    }
}
