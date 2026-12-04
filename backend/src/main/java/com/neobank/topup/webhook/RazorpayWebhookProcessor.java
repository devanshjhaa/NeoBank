package com.neobank.topup.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.common.exception.ApiException;
import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.persistence.PaymentIntentRecord;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import com.neobank.topup.service.CapturedTopupPostingService;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Set;

@Component
public class RazorpayWebhookProcessor {

    private static final Set<String> PAYMENT_EVENTS = Set.of("payment.captured", "order.paid");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PaymentIntentPersistence paymentIntentPersistence;
    private final RazorpayGateway razorpay;
    private final CapturedTopupPostingService capturedTopupPostingService;

    public RazorpayWebhookProcessor(
            PaymentIntentPersistence paymentIntentPersistence,
            RazorpayGateway razorpay,
            CapturedTopupPostingService capturedTopupPostingService) {
        this.paymentIntentPersistence = paymentIntentPersistence;
        this.razorpay = razorpay;
        this.capturedTopupPostingService = capturedTopupPostingService;
    }

    public void process(WebhookInboxRepository.InboxEvent event) {
        if ("INVALID_JSON".equals(event.eventType()) || "INVALID_EVENT_TYPE".equals(event.eventType())) {
            throw new WebhookProcessingException("INVALID_WEBHOOK_ENVELOPE", false);
        }
        if (!PAYMENT_EVENTS.contains(event.eventType())) {
            return;
        }

        JsonNode payload = readPayload(event.rawPayload());
        JsonNode paymentEntity = payload.path("payload").path("payment").path("entity");
        String paymentId = requiredText(paymentEntity, "id");
        String orderId = requiredText(paymentEntity, "order_id");
        long eventAmount = requiredAmount(paymentEntity);
        String eventCurrency = requiredText(paymentEntity, "currency");

        PaymentIntentRecord intent = paymentIntentPersistence.findByProviderOrderId(orderId)
                .orElseThrow(() -> new WebhookProcessingException("UNKNOWN_PROVIDER_ORDER", false));

        RazorpayGateway.Payment payment;
        try {
            payment = razorpay.fetchPayment(paymentId);
        } catch (RazorpayGatewayException ex) {
            throw ex;
        }

        if (!paymentId.equals(payment.id())
                || !orderId.equals(payment.orderId())
                || eventAmount != payment.amountPaise()
                || !eventCurrency.equals(payment.currency())) {
            paymentIntentPersistence.markReviewRequired(
                    intent.id(),
                    "Signed webhook payment details conflict with authoritative provider state");
            throw new WebhookProcessingException("WEBHOOK_PROVIDER_STATE_MISMATCH", false);
        }

        if (!"captured".equals(payment.status()) || !payment.captured()) {
            throw new WebhookProcessingException("PAYMENT_NOT_YET_CAPTURED", true);
        }
        if (payment.amountPaise() != intent.amountPaise()
                || !intent.currency().equals(payment.currency())) {
            paymentIntentPersistence.markReviewRequired(
                    intent.id(),
                    "Captured payment did not match the stored top-up intent");
            throw new WebhookProcessingException("PAYMENT_INTENT_AMOUNT_MISMATCH", false);
        }

        try {
            capturedTopupPostingService.recordVerifiedCapture(intent, payment, false);
        } catch (ApiException ex) {
            throw new WebhookProcessingException(ex.getCode(), false);
        }
    }

    private JsonNode readPayload(byte[] rawPayload) {
        try {
            JsonNode root = objectMapper.readTree(rawPayload);
            if (root == null || !root.isObject()) {
                throw new WebhookProcessingException("INVALID_WEBHOOK_ENVELOPE", false);
            }
            return root;
        } catch (IOException ex) {
            throw new WebhookProcessingException("INVALID_WEBHOOK_ENVELOPE", false);
        }
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new WebhookProcessingException("INVALID_WEBHOOK_PAYMENT_ENTITY", false);
        }
        return value.textValue();
    }

    private static long requiredAmount(JsonNode paymentEntity) {
        JsonNode amount = paymentEntity.get("amount");
        if (amount == null || !amount.canConvertToLong() || amount.longValue() <= 0) {
            throw new WebhookProcessingException("INVALID_WEBHOOK_PAYMENT_ENTITY", false);
        }
        return amount.longValue();
    }
}
