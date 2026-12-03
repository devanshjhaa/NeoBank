package com.neobank.topup.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class RazorpayApiClient implements RazorpayGateway {

    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9_]{5,64}");
    private static final URI BASE_URI = URI.create("https://api.razorpay.com/v1");

    private final boolean enabled;
    private final String keyId;
    private final String keySecret;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public RazorpayApiClient(
            @Value("${razorpay.enabled:false}") boolean enabled,
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret) {
        this.enabled = enabled;
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        if (enabled && (keyId.isBlank() || keySecret.isBlank() || !keyId.startsWith("rzp_test_"))) {
            throw new IllegalArgumentException(
                    "Enabled NeoBank 2.0 top-ups require Razorpay test credentials; live keys are not supported");
        }
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public String publicKeyId() {
        ensureEnabled();
        return keyId;
    }

    @Override
    public Order createOrder(long amountPaise, String currency, String receipt, UUID intentId) {
        ensureEnabled();
        Map<String, Object> payload = Map.of(
                "amount", amountPaise,
                "currency", currency,
                "receipt", receipt,
                "notes", Map.of("topup_intent_id", intentId.toString()));

        JsonNode response = send("POST", "/orders", payload);
        return new Order(
                requiredText(response, "id"),
                requiredLong(response, "amount"),
                requiredText(response, "currency"),
                requiredText(response, "status"));
    }

    @Override
    public Payment fetchPayment(String paymentId) {
        ensureEnabled();
        if (paymentId == null || !PROVIDER_ID.matcher(paymentId).matches()) {
            throw ApiException.badRequest("INVALID_PAYMENT_ID", "Payment ID format is invalid");
        }

        JsonNode response = send("GET", "/payments/" + paymentId, null);
        return new Payment(
                requiredText(response, "id"),
                requiredText(response, "order_id"),
                requiredLong(response, "amount"),
                requiredText(response, "currency"),
                requiredText(response, "status"),
                response.path("captured").asBoolean(false));
    }

    private JsonNode send(String method, String path, Object payload) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(BASE_URI + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", basicAuthorization())
                    .header("Accept", "application/json");

            if (payload == null) {
                request.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                request.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8));
            }

            HttpResponse<String> response = httpClient.send(
                    request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RazorpayGatewayException(
                        "Razorpay API returned HTTP " + response.statusCode());
            }
            JsonNode parsed = objectMapper.readTree(response.body());
            if (parsed == null || !parsed.isObject()) {
                throw new RazorpayGatewayException("Razorpay response is not a JSON object");
            }
            return parsed;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RazorpayGatewayException("Razorpay API request was interrupted", ex);
        } catch (IOException ex) {
            throw new RazorpayGatewayException("Razorpay API request failed", ex);
        }
    }

    private String basicAuthorization() {
        String credentials = keyId + ":" + keySecret;
        return "Basic " + Base64.getEncoder()
                .encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private void ensureEnabled() {
        if (!enabled) {
            throw ApiException.serviceUnavailable(
                    "RAZORPAY_DISABLED", "Razorpay top-ups are disabled until test credentials are configured");
        }
    }

    private static String requiredText(JsonNode node, String field) {
        String value = node.path(field).textValue();
        if (value == null || value.isBlank()) {
            throw new RazorpayGatewayException("Razorpay response is missing " + field);
        }
        return value;
    }

    private static long requiredLong(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.canConvertToLong()) {
            throw new RazorpayGatewayException("Razorpay response has invalid " + field);
        }
        return value.longValue();
    }
}
