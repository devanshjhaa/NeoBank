package com.neobank.common.security;

import com.neobank.common.exception.ApiException;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "a-webhook-signing-secret-with-at-least-32-bytes";
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(SECRET);

    @Test
    void acceptsHmacForExactRawBody() throws Exception {
        byte[] rawBody = "{\"event\":\"payment.captured\"}\n".getBytes(StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> verifier.verify(rawBody, signature(rawBody)));
    }

    @Test
    void rejectsSignatureWhenRawBodyDiffersByWhitespace() throws Exception {
        byte[] signedBody = "{\"event\":\"payment.captured\"}".getBytes(StandardCharsets.UTF_8);
        byte[] changedBody = "{\"event\": \"payment.captured\"}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> verifier.verify(changedBody, signature(signedBody)))
                .isInstanceOf(ApiException.class)
                .hasMessage("Webhook signature verification failed");
    }

    @Test
    void rejectsMalformedSignature() {
        assertThatThrownBy(() -> verifier.verify("{}".getBytes(StandardCharsets.UTF_8), "not-hex"))
                .isInstanceOf(ApiException.class)
                .hasMessage("Webhook signature verification failed");
    }

    private static String signature(byte[] rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(rawBody));
    }
}
