package com.neobank.topup.service;

import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.persistence.PaymentIntentPersistence.OrderRecoveryCandidate;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGateway.RecoveredOrder;
import com.neobank.topup.provider.RazorpayGatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
public class RazorpayUnknownOrderRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(RazorpayUnknownOrderRecoveryJob.class);
    private static final Set<String> RECOVERABLE_ORDER_STATUSES = Set.of("created", "attempted", "paid");
    private static final long BASE_RETRY_DELAY_SECONDS = 30;
    private static final long MAX_RETRY_DELAY_SECONDS = 3600;

    private final PaymentIntentPersistence persistence;
    private final RazorpayGateway razorpay;
    private final int batchSize;
    private final Duration leaseDuration;

    public RazorpayUnknownOrderRecoveryJob(
            PaymentIntentPersistence persistence,
            RazorpayGateway razorpay,
            @Value("${razorpay.order-recovery.batch-size:20}") int batchSize,
            @Value("${razorpay.order-recovery.lease-seconds:120}") long leaseSeconds) {
        this.persistence = persistence;
        this.razorpay = razorpay;
        this.batchSize = batchSize;
        this.leaseDuration = Duration.ofSeconds(leaseSeconds);
        if (batchSize < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("Order recovery batch size and lease duration must be positive");
        }
    }

    @Scheduled(fixedDelayString = "${razorpay.order-recovery.poll-interval-ms:30000}")
    public void recoverBatch() {
        if (!razorpay.isEnabled()) {
            return;
        }

        String leaseOwner = UUID.randomUUID().toString();
        var candidates = persistence.claimUnknownOrderRecoveryBatch(batchSize, leaseOwner, leaseDuration);
        for (OrderRecoveryCandidate candidate : candidates) {
            recover(candidate);
        }
    }

    private void recover(OrderRecoveryCandidate candidate) {
        String receipt = TopupService.receiptForIntent(candidate.intent().id());
        List<RecoveredOrder> orders;
        try {
            orders = razorpay.fetchOrdersByReceipt(receipt);
        } catch (RazorpayGatewayException ex) {
            persistence.scheduleUnknownOrderRecovery(
                    candidate.intent().id(),
                    candidate.leaseOwner(),
                    retryDelaySeconds(candidate.attempts()),
                    "PROVIDER_STATUS_UNAVAILABLE");
            log.warn("Razorpay unknown-order lookup deferred intentId={} errorCode={}",
                    candidate.intent().id(), "PROVIDER_STATUS_UNAVAILABLE", ex);
            return;
        }
        if (orders.isEmpty()) {
            persistence.scheduleUnknownOrderRecovery(
                    candidate.intent().id(),
                    candidate.leaseOwner(),
                    retryDelaySeconds(candidate.attempts()),
                    "ORDER_NOT_FOUND_BY_RECEIPT");
            return;
        }
        if (orders.size() != 1) {
            requireReview(candidate, "ORDER_RECEIPT_NOT_UNIQUE",
                    "Multiple provider orders were returned for the top-up receipt");
            return;
        }

        RecoveredOrder order = orders.getFirst();
        if (!isExpectedOrder(order, receipt, candidate)) {
            requireReview(candidate, "PROVIDER_ORDER_MISMATCH",
                    "Provider order did not match the stored receipt, amount, currency, or status");
            return;
        }

        try {
            persistence.recoverUnknownOrder(candidate, order, receipt);
        } catch (DuplicateKeyException ex) {
            requireReview(candidate, "PROVIDER_ORDER_ID_CONFLICT",
                    "Recovered provider order is already associated with another payment intent");
        }
    }

    private void requireReview(
            OrderRecoveryCandidate candidate,
            String errorCode,
            String reason) {
        persistence.markUnknownOrderReviewRequired(
                candidate.intent().id(), candidate.leaseOwner(), errorCode, reason);
        log.error("Razorpay unknown-order recovery requires review intentId={} errorCode={}",
                candidate.intent().id(), errorCode);
    }

    private static boolean isExpectedOrder(
            RecoveredOrder order,
            String receipt,
            OrderRecoveryCandidate candidate) {
        return order.id() != null
                && order.id().matches("[A-Za-z0-9_]{5,64}")
                && receipt.equals(order.receipt())
                && order.amountPaise() == candidate.intent().amountPaise()
                && candidate.intent().currency().equals(order.currency())
                && order.status() != null
                && RECOVERABLE_ORDER_STATUSES.contains(order.status());
    }

    private static long retryDelaySeconds(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 7);
        return Math.min(MAX_RETRY_DELAY_SECONDS, BASE_RETRY_DELAY_SECONDS << exponent);
    }
}
