package com.neobank.topup.webhook;

import com.neobank.common.exception.ApiException;
import com.neobank.common.security.WebhookSignatureVerifier;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/webhooks")
public class TopupWebhookController {

    private static final int MAX_PAYLOAD_BYTES = 256 * 1024;
    private static final Pattern EVENT_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,255}");

    private final WebhookSignatureVerifier signatureVerifier;
    private final RazorpayWebhookService webhookService;

    public TopupWebhookController(
            WebhookSignatureVerifier signatureVerifier,
            RazorpayWebhookService webhookService) {
        this.signatureVerifier = signatureVerifier;
        this.webhookService = webhookService;
    }

    @PostMapping(path = "/razorpay", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> receiveRazorpayWebhook(
            HttpServletRequest request,
            @RequestHeader("X-Razorpay-Signature") String signature,
            @RequestHeader("X-Razorpay-Event-Id") String eventId) throws IOException {
        if (request.getContentLength() > MAX_PAYLOAD_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "WEBHOOK_PAYLOAD_TOO_LARGE",
                    "Webhook payload exceeds the allowed size");
        }
        byte[] rawPayload = request.getInputStream().readNBytes(MAX_PAYLOAD_BYTES + 1);
        if (rawPayload.length > MAX_PAYLOAD_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "WEBHOOK_PAYLOAD_TOO_LARGE",
                    "Webhook payload exceeds the allowed size");
        }

        signatureVerifier.verify(rawPayload, signature);
        if (eventId == null || !EVENT_ID.matcher(eventId).matches()) {
            throw ApiException.badRequest("INVALID_WEBHOOK_EVENT_ID", "Webhook event ID is invalid");
        }

        boolean accepted = webhookService.accept(eventId, rawPayload);
        return accepted ? ResponseEntity.accepted().build() : ResponseEntity.ok().build();
    }

    @PostMapping("/topup/confirm")
    public void confirmTopup() {
        throw ApiException.gone(
                "TOPUP_WEBHOOK_RETIRED",
                "Use the authenticated Razorpay webhook endpoint");
    }
}
