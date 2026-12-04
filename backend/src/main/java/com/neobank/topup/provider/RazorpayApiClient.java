package com.neobank.topup.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class RazorpayApiClient implements RazorpayGateway {

    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9_]{5,64}");
    private static final Pattern TOPUP_RECEIPT = Pattern.compile("nb-[0-9a-f]{32}");
    private static final URI BASE_URI = URI.create("https://api.razorpay.com/v1");

    private final boolean enabled;
    private final String keyId;
    private final String keySecret;
    private final URI baseUri;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public RazorpayApiClient(
            @Value("${razorpay.enabled:false}") boolean enabled,
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret) {
        this(enabled, keyId, keySecret, BASE_URI);
    }

    RazorpayApiClient(boolean enabled, String keyId, String keySecret, URI baseUri) {
        this.enabled = enabled;
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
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

        return parsePayment(send("GET", "/payments/" + paymentId, null));
    }

    @Override
    public List<Payment> fetchPaymentsForOrder(String orderId) {
        ensureEnabled();
        if (orderId == null || !PROVIDER_ID.matcher(orderId).matches()) {
            throw new RazorpayGatewayException("Stored Razorpay order ID is invalid");
        }

        JsonNode response = send("GET", "/orders/" + orderId + "/payments", null);
        JsonNode items = response.path("items");
        if (!items.isArray()) {
            throw new RazorpayGatewayException("Razorpay order payments response has no items array");
        }

        List<Payment> payments = new ArrayList<>(items.size());
        for (JsonNode item : items) {
            if (!item.isObject()) {
                throw new RazorpayGatewayException("Razorpay order payments response contains an invalid item");
            }
            payments.add(parsePayment(item));
        }
        return List.copyOf(payments);
    }

    @Override
    public List<RecoveredOrder> fetchOrdersByReceipt(String receipt) {
        ensureEnabled();
        if (receipt == null || !TOPUP_RECEIPT.matcher(receipt).matches()) {
            throw new RazorpayGatewayException("Top-up receipt format is invalid");
        }

        JsonNode response = send("GET", "/orders?receipt=" + receipt + "&count=100", null);
        JsonNode items = response.path("items");
        if (!items.isArray()) {
            throw new RazorpayGatewayException("Razorpay orders response has no items array");
        }

        List<RecoveredOrder> orders = new ArrayList<>(items.size());
        for (JsonNode item : items) {
            if (!item.isObject()) {
                throw new RazorpayGatewayException("Razorpay orders response contains an invalid item");
            }
            orders.add(new RecoveredOrder(
                    requiredText(item, "id"),
                    requiredLong(item, "amount"),
                    requiredText(item, "currency"),
                    requiredText(item, "receipt"),
                    requiredText(item, "status")));
        }
        return List.copyOf(orders);
    }

    private JsonNode send(String method, String path, Object payload) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUri + path))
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

    private static Payment parsePayment(JsonNode response) {
        return new Payment(
                requiredText(response, "id"),
                requiredText(response, "order_id"),
                requiredLong(response, "amount"),
                requiredText(response, "currency"),
                requiredText(response, "status"),
                requiredBoolean(response, "captured"));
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

    private static boolean requiredBoolean(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isBoolean()) {
            throw new RazorpayGatewayException("Razorpay response has invalid " + field);
        }
        return value.booleanValue();
    }
}
