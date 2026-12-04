package com.neobank.topup.provider;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RazorpayApiClientTest {

    @Test
    void fetchPaymentsForOrderUsesAuthenticatedProviderEndpointAndValidatesItems() throws IOException {
        String validResponse = """
                {"entity":"collection","count":1,"items":[
                  {"id":"pay_12345","order_id":"order_12345","amount":25000,
                   "currency":"INR","status":"captured","captured":true}
                ]}
                """;
        AtomicReference<String> responseBody = new AtomicReference<>(validResponse);
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> requestMethod = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestMethod.set(exchange.getRequestMethod());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            RazorpayApiClient client = new RazorpayApiClient(true, "rzp_test_id", "secret", baseUri);

            assertThat(client.fetchPaymentsForOrder("order_12345"))
                    .containsExactly(new RazorpayGateway.Payment(
                            "pay_12345", "order_12345", 25_000, "INR", "captured", true));
            assertThat(requestPath.get()).isEqualTo("/v1/orders/order_12345/payments");
            assertThat(requestMethod.get()).isEqualTo("GET");
            assertThat(authorization.get()).isEqualTo("Basic " + Base64.getEncoder()
                    .encodeToString("rzp_test_id:secret".getBytes(StandardCharsets.UTF_8)));

            responseBody.set("""
                    {"entity":"collection","count":1,"items":[
                      {"id":"pay_12345","order_id":"order_12345","amount":25000,
                       "currency":"INR","status":"captured","captured":"yes"}
                    ]}
                    """);
            assertThatThrownBy(() -> client.fetchPaymentsForOrder("order_12345"))
                    .isInstanceOf(RazorpayGatewayException.class)
                    .hasMessageContaining("captured");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchOrdersByReceiptUsesReceiptFilterAndParsesOrderDetails() throws IOException {
        String receipt = "nb-0123456789abcdef0123456789abcdef";
        String responseBody = """
                {"entity":"collection","count":1,"items":[
                  {"id":"order_12345","amount":25000,"currency":"INR",
                   "receipt":"%s","status":"paid"}
                ]}
                """.formatted(receipt);
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> requestQuery = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            RazorpayApiClient client = new RazorpayApiClient(true, "rzp_test_id", "secret", baseUri);

            assertThat(client.fetchOrdersByReceipt(receipt))
                    .containsExactly(new RazorpayGateway.RecoveredOrder(
                            "order_12345", 25_000, "INR", receipt, "paid"));
            assertThat(requestPath.get()).isEqualTo("/v1/orders");
            assertThat(requestQuery.get()).isEqualTo("receipt=" + receipt + "&count=100");
        } finally {
            server.stop(0);
        }
    }
}
