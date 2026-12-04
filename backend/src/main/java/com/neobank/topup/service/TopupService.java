package com.neobank.topup.service;

import com.neobank.common.exception.ApiException;
import com.neobank.topup.dto.CreateTopupRequest;
import com.neobank.topup.dto.TopupOrderResponse;
import com.neobank.topup.dto.TopupStatusResponse;
import com.neobank.topup.dto.VerifyTopupRequest;
import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.persistence.PaymentIntentRecord;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import com.neobank.wallet.service.WalletService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class TopupService {

    private static final long MIN_AMOUNT_PAISE = 100;

    private final PaymentIntentPersistence persistence;
    private final RazorpayGateway razorpay;
    private final CheckoutSignatureVerifier signatureVerifier;
    private final WalletService walletService;
    private final CapturedTopupPostingService capturedTopupPostingService;
    private final long maxAmountPaise;

    public TopupService(
            PaymentIntentPersistence persistence,
            RazorpayGateway razorpay,
            CheckoutSignatureVerifier signatureVerifier,
            WalletService walletService,
            CapturedTopupPostingService capturedTopupPostingService,
            @Value("${topup.max-amount-paise:1000000}") long maxAmountPaise) {
        this.persistence = persistence;
        this.razorpay = razorpay;
        this.signatureVerifier = signatureVerifier;
        this.walletService = walletService;
        this.capturedTopupPostingService = capturedTopupPostingService;
        this.maxAmountPaise = maxAmountPaise;
        if (maxAmountPaise < MIN_AMOUNT_PAISE) {
            throw new IllegalArgumentException("TOPUP_MAX_AMOUNT_PAISE must be at least 100");
        }
    }

    public TopupOrderResponse createOrder(
            Long userId,
            String idempotencyKey,
            CreateTopupRequest request) {
        idempotencyKey = validateRequestShape(idempotencyKey, request);
        String requestHash = requestHash(request.amountPaise(), request.currency());

        PaymentIntentRecord existing = persistence.findByUserAndKey(userId, idempotencyKey).orElse(null);
        if (existing != null) {
            return existingOrder(existing, requestHash, razorpay.isEnabled() ? razorpay.publicKeyId() : null);
        }

        validateAmountRange(request.amountPaise());
        if (!razorpay.isEnabled()) {
            throw ApiException.serviceUnavailable(
                    "RAZORPAY_DISABLED", "Razorpay top-ups are disabled until test credentials are configured");
        }
        walletService.validateCreditAllowed(userId);
        String publicKeyId = razorpay.publicKeyId();

        PaymentIntentPersistence.Reservation reservation;
        try {
            reservation = persistence.reserve(
                    UUID.randomUUID(),
                    userId,
                    request.amountPaise(),
                    request.currency(),
                    idempotencyKey,
                    requestHash);
        } catch (DuplicateKeyException ex) {
            PaymentIntentRecord existingAfterRace = persistence.findByUserAndKey(userId, idempotencyKey)
                    .orElseThrow(() -> ex);
            return existingOrder(existingAfterRace, requestHash, publicKeyId);
        }

        if (!reservation.created()) {
            return existingOrder(reservation.intent(), requestHash, publicKeyId);
        }

        PaymentIntentRecord intent = reservation.intent();
        String receipt = receiptForIntent(intent.id());
        RazorpayGateway.Order order;
        try {
            order = razorpay.createOrder(
                    intent.amountPaise(), intent.currency(), receipt, intent.id());
        } catch (RazorpayGatewayException ex) {
            persistence.markOrderUnknown(intent.id());
            throw ApiException.badGateway(
                    "RAZORPAY_ORDER_UNKNOWN",
                    "Order creation could not be confirmed; do not retry with a new idempotency key");
        }

        if (!isExpectedOrder(order, intent)) {
            persistence.markReviewRequired(intent.id(), "Razorpay order response did not match the stored intent");
            throw ApiException.badGateway("RAZORPAY_ORDER_MISMATCH", "Provider order requires reconciliation");
        }

        persistence.markOrderCreated(intent.id(), order, receipt);
        PaymentIntentRecord created = persistence.findById(intent.id(), userId).orElseThrow();
        return orderResponse(created, publicKeyId);
    }

    public TopupStatusResponse verifyCheckout(
            Long userId,
            UUID intentId,
            VerifyTopupRequest request) {
        PaymentIntentRecord intent = persistence.findById(intentId, userId)
                .orElseThrow(() -> ApiException.notFound("Top-up intent not found"));

        if (!"ORDER_CREATED".equals(intent.status())
                && !"CAPTURED_PENDING_POSTING".equals(intent.status())
                && !"CAPTURED_POSTED".equals(intent.status())) {
            throw ApiException.conflict("TOPUP_NOT_VERIFIABLE", "Top-up intent is not ready for verification");
        }
        if (intent.providerOrderId() == null || !intent.providerOrderId().equals(request.orderId())) {
            throw ApiException.unauthorized("ORDER_ID_MISMATCH", "Checkout order does not match this top-up");
        }
        if (!signatureVerifier.isValid(intent.providerOrderId(), request.paymentId(), request.signature())) {
            throw ApiException.unauthorized("INVALID_CHECKOUT_SIGNATURE", "Checkout signature is invalid");
        }

        RazorpayGateway.Payment payment;
        try {
            payment = razorpay.fetchPayment(request.paymentId());
        } catch (RazorpayGatewayException ex) {
            throw ApiException.badGateway("RAZORPAY_STATUS_UNAVAILABLE", "Payment status could not be verified");
        }

        if (!request.paymentId().equals(payment.id())
                || !intent.providerOrderId().equals(payment.orderId())
                || payment.amountPaise() != intent.amountPaise()
                || !intent.currency().equals(payment.currency())) {
            persistence.markReviewRequired(intent.id(), "Captured payment did not match the stored order and amount");
            return statusResponse(persistence.findById(intent.id(), userId).orElseThrow());
        }

        if (!"captured".equals(payment.status()) || !payment.captured()) {
            throw ApiException.conflict(
                    "PAYMENT_NOT_CAPTURED",
                    "Payment is not captured; wallet value has not been added");
        }

        PaymentIntentRecord verified = capturedTopupPostingService.recordVerifiedCapture(intent, payment, true);
        return statusResponse(verified);
    }

    public TopupStatusResponse getStatus(Long userId, UUID intentId) {
        PaymentIntentRecord intent = persistence.findById(intentId, userId)
                .orElseThrow(() -> ApiException.notFound("Top-up intent not found"));
        return statusResponse(intent);
    }

    private String validateRequestShape(String idempotencyKey, CreateTopupRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 128 characters");
        }
        if (request == null || request.amountPaise() == null || request.amountPaise() <= 0
                || !"INR".equals(request.currency())) {
            throw ApiException.badRequest(
                    "INVALID_TOPUP_AMOUNT",
                    "Top-up amount must be a positive integer number of paise in INR");
        }
        return idempotencyKey.trim();
    }

    private void validateAmountRange(long amountPaise) {
        if (amountPaise < MIN_AMOUNT_PAISE || amountPaise > maxAmountPaise) {
            throw ApiException.badRequest(
                    "INVALID_TOPUP_AMOUNT",
                    "Top-up amount must be between 100 and " + maxAmountPaise + " paise in INR");
        }
    }

    private TopupOrderResponse existingOrder(
            PaymentIntentRecord intent,
            String requestHash,
            String publicKeyId) {
        if (!intent.requestHash().equals(requestHash)) {
            throw ApiException.conflict(
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different top-up request");
        }
        if ("ORDER_UNKNOWN".equals(intent.status()) || "ORDER_CREATING".equals(intent.status())) {
            throw ApiException.conflict(
                    "TOPUP_ORDER_UNRESOLVED",
                    "The provider order outcome is unresolved; do not create another order");
        }
        return orderResponse(intent, publicKeyId);
    }

    private static boolean isExpectedOrder(RazorpayGateway.Order order, PaymentIntentRecord intent) {
        return order != null
                && order.id() != null
                && order.id().matches("[A-Za-z0-9_]{5,64}")
                && order.amountPaise() == intent.amountPaise()
                && intent.currency().equals(order.currency())
                && "created".equals(order.status());
    }

    private static TopupOrderResponse orderResponse(PaymentIntentRecord intent, String publicKeyId) {
        return new TopupOrderResponse(
                intent.id(),
                intent.amountPaise(),
                intent.currency(),
                intent.status(),
                intent.providerOrderId(),
                publicKeyId,
                intent.createdAt());
    }

    private static TopupStatusResponse statusResponse(PaymentIntentRecord intent) {
        return new TopupStatusResponse(
                intent.id(),
                intent.amountPaise(),
                intent.currency(),
                intent.status(),
                intent.providerOrderId(),
                intent.createdAt());
    }

    private static String requestHash(long amountPaise, String currency) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((amountPaise + "\n" + currency).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }

        static String receiptForIntent(UUID intentId) {
            return "nb-" + intentId.toString().replace("-", "");
        }
    }
}
