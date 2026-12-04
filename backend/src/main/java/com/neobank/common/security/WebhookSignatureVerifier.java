package com.neobank.common.security;

import com.neobank.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

@Component
public class WebhookSignatureVerifier {

    private final byte[] webhookSecret;

    public WebhookSignatureVerifier(
            @Value("${razorpay.webhook-secret}") String webhookSecret) {
        if (webhookSecret == null || webhookSecret.isBlank()
                || webhookSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(
                    "RAZORPAY_WEBHOOK_SECRET must be nonblank and at least 32 bytes");
        }
        this.webhookSecret = webhookSecret.getBytes(StandardCharsets.UTF_8);
    }

    public void verify(byte[] rawPayload, String signature) {
        if (rawPayload == null) {
            throw ApiException.badRequest("MISSING_WEBHOOK_BODY", "Webhook body is required");
        }
        if (signature == null || signature.isBlank()) {
            throw ApiException.unauthorized("MISSING_SIGNATURE", "Webhook signature is required");
        }
        if (signature.length() != 64) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }

        byte[] supplied;
        try {
            supplied = HexFormat.of().parseHex(signature);
        } catch (IllegalArgumentException ex) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }
        if (!java.security.MessageDigest.isEqual(computeHmac(rawPayload), supplied)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    private byte[] computeHmac(byte[] rawPayload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret, "HmacSHA256"));
            return mac.doFinal(rawPayload);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new RuntimeException("HMAC computation failed", e);
        }
    }
}
