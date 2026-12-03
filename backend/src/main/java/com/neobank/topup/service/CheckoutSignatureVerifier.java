package com.neobank.topup.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

@Component
public class CheckoutSignatureVerifier {

    private final String keySecret;

    public CheckoutSignatureVerifier(@Value("${razorpay.key-secret:}") String keySecret) {
        this.keySecret = keySecret;
    }

    public boolean isValid(String storedOrderId, String paymentId, String signature) {
        if (keySecret.isBlank()
                || storedOrderId == null
                || paymentId == null
                || signature == null
                || !signature.matches("[0-9a-fA-F]{64}")) {
            return false;
        }

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(
                    (storedOrderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));
            byte[] actual = HexFormat.of().parseHex(signature);
            return MessageDigest.isEqual(expected, actual);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to calculate Razorpay Checkout signature", ex);
        }
    }
}
