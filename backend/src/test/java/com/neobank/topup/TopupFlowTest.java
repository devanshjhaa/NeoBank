package com.neobank.topup;

import com.neobank.auth.security.JwtProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.topup.dto.TopupOrderResponse;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import com.neobank.user.entity.User;
import com.neobank.user.repository.UserRepository;
import com.neobank.wallet.entity.Wallet;
import com.neobank.wallet.repository.WalletRepository;
import com.neobank.wallet.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@Import(TopupFlowTest.FakeRazorpayConfiguration.class)
class TopupFlowTest {

        @Container
        @ServiceConnection
        static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

        @Container
        @ServiceConnection(name = "redis")
        static GenericContainer<?> redis = new GenericContainer<>("redis:7").withExposedPorts(6379);

        @Autowired
        MockMvc mvc;
        @Autowired
        UserRepository userRepository;
        @Autowired
        WalletRepository walletRepository;
        @Autowired
        WalletService walletService;
        @Autowired
        JdbcTemplate jdbcTemplate;
        @Autowired
        JwtProvider jwtProvider;
        ObjectMapper objectMapper = new ObjectMapper();
        @Autowired
        FakeRazorpayGateway razorpayGateway;

        @BeforeEach
        void resetFakeProvider() {
                razorpayGateway.reset();
        }

        @Test
        void retiredTopupConfirmation_doesNotCreditWallet() throws Exception {

                User user = User.createWithEmail("topup@example.com", "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());
                walletService.creditWallet(user.getId(), new BigDecimal("100"));

                String token = jwtProvider.createToken(
                                user.getId(), user.getEmail(), user.getTier());

                mvc.perform(post("/topup/confirm")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {"amount":250,"idempotencyKey":"topup-test-1","gatewayRef":"gw-ref-1"}
                                                """))
                                .andExpect(status().isGone());

                Wallet updated = walletRepository.findByUserId(user.getId()).orElseThrow();
                assertThat(updated.getBalance()).isEqualByComparingTo("100");
        }

        @Test
        void retiredTopupWebhook_doesNotCreditWallet() throws Exception {
                User user = User.createWithEmail("topup-webhook@example.com", "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());

                mvc.perform(post("/webhooks/topup/confirm"))
                                .andExpect(status().isGone());

                Wallet wallet = walletRepository.findByUserId(user.getId()).orElseThrow();
                assertThat(wallet.getBalance()).isEqualByComparingTo("0");
        }

        @Test
        void retiredPremiumUpgrade_doesNotChangeUserTier() throws Exception {
                User user = User.createWithEmail("premium-upgrade@example.com", "hash");
                userRepository.save(user);

                String token = jwtProvider.createToken(
                                user.getId(), user.getEmail(), user.getTier());

                mvc.perform(post("/premium/upgrade")
                                .header("Authorization", "Bearer " + token))
                                .andExpect(status().isGone());

                User unchanged = userRepository.findById(user.getId()).orElseThrow();
                assertThat(unchanged.getTier()).isEqualTo(user.getTier());
        }

        @Test
        void topupOrderIsCreatedServerSideAndIdempotent_withoutCreditingWallet() throws Exception {
                User user = createUser("topup-order@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();

                TopupOrderResponse created = createOrder(token, idempotencyKey, 25_000);

                assertThat(created.status()).isEqualTo("ORDER_CREATED");
                assertThat(created.razorpayKeyId()).isEqualTo("rzp_test_neobank");
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT amount_paise FROM provider_orders WHERE provider_order_id = ?",
                        Long.class,
                        created.razorpayOrderId())).isEqualTo(25_000L);

                TopupOrderResponse retry = createOrder(token, idempotencyKey, 25_000);
                assertThat(retry.topupIntentId()).isEqualTo(created.topupIntentId());
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":26000,"currency":"INR"}
                                        """))
                        .andExpect(status().isConflict());

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":1000001,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadRequest());

                Wallet unchanged = walletRepository.findByUserId(user.getId()).orElseThrow();
                assertThat(unchanged.getBalance()).isEqualByComparingTo("100");
        }

        @Test
        void ambiguousOrderCreationIsNotRetriedWithSameKey() throws Exception {
                User user = createUser("topup-unknown-order@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();
                razorpayGateway.failNextOrderCreation();

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadGateway())
                        .andExpect(jsonPath("$.error.code").value("RAZORPAY_ORDER_UNKNOWN"));

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code").value("TOPUP_ORDER_UNRESOLVED"));

                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);
        }

        @Test
        void checkoutVerificationRequiresProviderCaptureAndNeverCreditsWallet() throws Exception {
                User user = createUser("topup-verify@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_test_12345";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                String signature = signature(order.razorpayOrderId(), paymentId);
                String callback = """
                        {"paymentId":"%s","orderId":"%s","signature":"%s"}
                        """.formatted(paymentId, order.razorpayOrderId(), signature);

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(callback))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("CAPTURED_PENDING_POSTING"));

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(callback))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("CAPTURED_PENDING_POSTING"));

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM payment_attempts WHERE provider_payment_id = ?",
                        Long.class,
                        paymentId)).isEqualTo(1L);
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("100");
        }

        @Test
        void invalidCheckoutSignatureDoesNotQueryOrCreditPayment() throws Exception {
                User user = createUser("topup-invalid-signature@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"paymentId":"pay_test_12345","orderId":"%s","signature":"%064d"}
                                        """.formatted(order.razorpayOrderId(), 0)))
                        .andExpect(status().isUnauthorized());

                assertThat(razorpayGateway.paymentFetches()).isZero();
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("100");
        }

        @Test
        void capturedPaymentAmountMismatchRequiresReview_withoutCreditingWallet() throws Exception {
                User user = createUser("topup-mismatch@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_test_mismatch";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_001, "INR", "captured", true));

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"paymentId":"%s","orderId":"%s","signature":"%s"}
                                        """.formatted(
                                        paymentId,
                                        order.razorpayOrderId(),
                                        signature(order.razorpayOrderId(), paymentId))))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("REVIEW_REQUIRED"));

                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("100");
        }

        private TopupOrderResponse createOrder(String token, String idempotencyKey, long amountPaise)
                throws Exception {
                String response = mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":%d,"currency":"INR"}
                                        """.formatted(amountPaise)))
                        .andExpect(status().isCreated())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                JsonNode json = objectMapper.readTree(response);
                return new TopupOrderResponse(
                        UUID.fromString(json.path("topupIntentId").asText()),
                        json.path("amountPaise").asLong(),
                        json.path("currency").asText(),
                        json.path("status").asText(),
                        json.path("razorpayOrderId").asText(),
                        json.path("razorpayKeyId").asText(),
                        Instant.parse(json.path("createdAt").asText()));
        }

        private User createUser(String email) {
                User user = User.createWithEmail(email, "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());
                return user;
        }

        private static String signature(String orderId, String paymentId) throws Exception {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(
                        "test-razorpay-key-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                return java.util.HexFormat.of().formatHex(mac.doFinal(
                        (orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8)));
        }

        @TestConfiguration
        static class FakeRazorpayConfiguration {

                @Bean
                @Primary
                FakeRazorpayGateway fakeRazorpayGateway() {
                        return new FakeRazorpayGateway();
                }
        }

        static class FakeRazorpayGateway implements RazorpayGateway {

                private final AtomicInteger orderCreationCount = new AtomicInteger();
                private final AtomicInteger paymentFetches = new AtomicInteger();
                private final AtomicReference<Payment> payment = new AtomicReference<>();
                private volatile boolean failOrderCreation;

                @Override
                public boolean isEnabled() {
                        return true;
                }

                @Override
                public String publicKeyId() {
                        return "rzp_test_neobank";
                }

                @Override
                public Order createOrder(long amountPaise, String currency, String receipt, UUID intentId) {
                        orderCreationCount.incrementAndGet();
                        if (failOrderCreation) {
                                failOrderCreation = false;
                                throw new RazorpayGatewayException("Simulated ambiguous provider outcome");
                        }
                        return new Order(
                                "order_test_" + UUID.randomUUID().toString().replace("-", ""),
                                amountPaise,
                                currency,
                                "created");
                }

                @Override
                public Payment fetchPayment(String paymentId) {
                        paymentFetches.incrementAndGet();
                        Payment current = payment.get();
                        if (current == null || !current.id().equals(paymentId)) {
                                throw new IllegalStateException("Unexpected fake payment lookup");
                        }
                        return current;
                }

                void setPayment(Payment value) {
                        payment.set(value);
                }

                int orderCreations() {
                        return orderCreationCount.get();
                }

                int paymentFetches() {
                        return paymentFetches.get();
                }

                void failNextOrderCreation() {
                        failOrderCreation = true;
                }

                void reset() {
                        orderCreationCount.set(0);
                        paymentFetches.set(0);
                        payment.set(null);
                        failOrderCreation = false;
                }
        }
}
