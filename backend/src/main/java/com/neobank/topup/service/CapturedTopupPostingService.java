package com.neobank.topup.service;

import com.neobank.common.outbox.OutboxService;
import com.neobank.common.transaction.FinancialTransactionRetry;
import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.persistence.PaymentIntentRecord;
import com.neobank.topup.persistence.TopupCaptureRepairPersistence;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.wallet.service.WalletService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;

@Service
public class CapturedTopupPostingService {

    private final PaymentIntentPersistence persistence;
    private final WalletService walletService;
    private final OutboxService outboxService;
    private final FinancialTransactionRetry financialTransactionRetry;
    private final TopupCaptureRepairPersistence captureRepairPersistence;

    public CapturedTopupPostingService(
            PaymentIntentPersistence persistence,
            WalletService walletService,
            OutboxService outboxService,
            FinancialTransactionRetry financialTransactionRetry,
            TopupCaptureRepairPersistence captureRepairPersistence) {
        this.persistence = persistence;
        this.walletService = walletService;
        this.outboxService = outboxService;
        this.financialTransactionRetry = financialTransactionRetry;
        this.captureRepairPersistence = captureRepairPersistence;
    }

    public PaymentIntentRecord recordVerifiedCapture(
            PaymentIntentRecord intent,
            RazorpayGateway.Payment payment,
            boolean checkoutSignatureVerified) {
        return financialTransactionRetry.execute(
                "captured-topup-posting",
                () -> recordVerifiedCaptureWithinTransaction(intent, payment, checkoutSignatureVerified));
    }

    public PaymentIntentRecord approveReviewRepair(
            long requestId,
            long checkerUserId,
            String checkerReason,
            RazorpayGateway.Payment payment) {
        return financialTransactionRetry.execute("topup-capture-review-repair", () -> {
            PaymentIntentRecord intent = captureRepairPersistence.recordCaptureForRepair(
                    requestId, checkerUserId, payment);
            BigDecimal amount = BigDecimal.valueOf(payment.amountPaise(), 2);
            walletService.creditCapturedTopup(intent.userId(), amount, payment.id());
            outboxService.save("TOPUP_COMPLETED", Map.of(
                    "userId", intent.userId(),
                    "amount", amount.toPlainString(),
                    "intentId", intent.id().toString(),
                    "paymentId", payment.id()));
            persistence.markCapturedPosted(intent.id());
            long journalId = captureRepairPersistence.findCaptureJournalId(payment.id());
            captureRepairPersistence.markApproved(requestId, checkerUserId, checkerReason, journalId);
            return persistence.findById(intent.id(), intent.userId()).orElseThrow();
        });
    }

    private PaymentIntentRecord recordVerifiedCaptureWithinTransaction(
            PaymentIntentRecord intent,
            RazorpayGateway.Payment payment,
            boolean checkoutSignatureVerified) {
        if (payment.id() == null
                || payment.id().isBlank()
                || intent.providerOrderId() == null
                || !intent.providerOrderId().equals(payment.orderId())
                || intent.amountPaise() != payment.amountPaise()
                || !intent.currency().equals(payment.currency())
                || !"captured".equals(payment.status())
                || !payment.captured()) {
            persistence.markReviewRequired(
                    intent.id(),
                    "Captured payment did not match the stored order, amount, currency, or provider state");
            return persistence.findById(intent.id(), intent.userId()).orElseThrow();
        }

        PaymentIntentRecord captured = persistence.recordCapturedPayment(
                intent, payment, checkoutSignatureVerified);
        if (!"CAPTURED_PENDING_POSTING".equals(captured.status())) {
            return captured;
        }

        BigDecimal amount = BigDecimal.valueOf(payment.amountPaise(), 2);
        walletService.creditCapturedTopup(intent.userId(), amount, payment.id());
        outboxService.save("TOPUP_COMPLETED", Map.of(
                "userId", intent.userId(),
                "amount", amount.toPlainString(),
                "intentId", intent.id().toString(),
                "paymentId", payment.id()));
        persistence.markCapturedPosted(intent.id());
        return persistence.findById(intent.id(), intent.userId()).orElseThrow();
    }
}
