package com.neobank.topup;

import com.neobank.auth.security.JwtProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.topup.dto.TopupOrderResponse;
import com.neobank.topup.persistence.PaymentIntentPersistence;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import com.neobank.topup.service.RazorpayTopupReconciliationJob;
import com.neobank.topup.service.RazorpayUnknownOrderRecoveryJob;
import com.neobank.topup.webhook.RazorpayWebhookJob;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {
        "razorpay.reconciliation.poll-interval-ms=3600000",
        "razorpay.order-recovery.poll-interval-ms=3600000"
})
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
        @Autowired
        RazorpayWebhookJob razorpayWebhookJob;
        @Autowired
        RazorpayTopupReconciliationJob razorpayTopupReconciliationJob;
        @Autowired
        RazorpayUnknownOrderRecoveryJob razorpayUnknownOrderRecoveryJob;
        @Autowired
        PaymentIntentPersistence paymentIntentPersistence;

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
        void razorpayWebhookAndCheckoutPostOneBalancedTopupAtomically() throws Exception {
                User user = createUser("razorpay-webhook@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_webhook_12345";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                byte[] rawPayload = capturedPaymentEvent(paymentId, order.razorpayOrderId(), 25_000)
                        .getBytes(StandardCharsets.UTF_8);
                String signature = webhookSignature(rawPayload);

                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", signature)
                                .header("X-Razorpay-Event-Id", "evt_webhook_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isAccepted());

                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", signature)
                                .header("X-Razorpay-Event-Id", "evt_webhook_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isOk());

                razorpayWebhookJob.processBatch();

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_webhook_12345'
                        """, String.class)).isEqualTo("PROCESSED");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT attempt_status FROM payment_attempts WHERE provider_payment_id = ?
                        """, String.class, paymentId)).isEqualTo("CAPTURED");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT checkout_signature_verified FROM payment_attempts
                         WHERE provider_payment_id = ?
                        """, Boolean.class, paymentId)).isFalse();
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM payment_intents WHERE id = ?
                        """, String.class, order.topupIntentId())).isEqualTo("CAPTURED_POSTED");
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("250");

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
                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));

                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void checkoutAndWebhookRaceCreateOneTopupPosting() throws Exception {
                User user = createUser("topup-race@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_race_12345";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                byte[] rawPayload = capturedPaymentEvent(paymentId, order.razorpayOrderId(), 25_000)
                        .getBytes(StandardCharsets.UTF_8);
                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", webhookSignature(rawPayload))
                                .header("X-Razorpay-Event-Id", "evt_topup_race_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isAccepted());

                String callback = """
                        {"paymentId":"%s","orderId":"%s","signature":"%s"}
                        """.formatted(
                        paymentId,
                        order.razorpayOrderId(),
                        signature(order.razorpayOrderId(), paymentId));
                CountDownLatch start = new CountDownLatch(1);
                ExecutorService executor = Executors.newFixedThreadPool(2);
                try {
                        var checkout = executor.submit(() -> {
                                start.await();
                                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                                .header("Authorization", "Bearer " + token)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(callback))
                                        .andExpect(status().isAccepted())
                                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));
                                return null;
                        });
                        var webhook = executor.submit(() -> {
                                start.await();
                                razorpayWebhookJob.processBatch();
                                return null;
                        });
                        start.countDown();
                        checkout.get(30, TimeUnit.SECONDS);
                        webhook.get(30, TimeUnit.SECONDS);
                } finally {
                        executor.shutdownNow();
                }

                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("250");
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void reconciliationRecoversCaptureAfterCheckoutCrashOrMissingWebhook() throws Exception {
                User user = createUser("topup-missing-webhook@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_reconcile_missing_webhook";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));

                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM payment_intents WHERE id = ?
                        """, String.class, order.topupIntentId())).isEqualTo("CAPTURED_POSTED");
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");

                jdbcTemplate.update("""
                        UPDATE provider_orders SET reconciliation_next_at = now()
                         WHERE provider_order_id = ?
                        """, order.razorpayOrderId());
                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(razorpayGateway.orderPaymentListFetches()).isEqualTo(1);
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void reconciliationDoesNotCreditAuthorizedPaymentAndFindsLaterCapture() throws Exception {
                User user = createUser("topup-reconcile-authorized@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_reconcile_delayed_capture";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "authorized", false));

                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("0");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?",
                        String.class,
                        order.topupIntentId())).isEqualTo("ORDER_CREATED");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM payment_attempts WHERE provider_payment_id = ?",
                        Long.class,
                        paymentId)).isZero();

                makeReconciliationDue(order.razorpayOrderId());
                razorpayGateway.setPaymentsForOrder(order.razorpayOrderId(), List.of(
                        new RazorpayGateway.Payment(
                                paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true)));
                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?",
                        String.class,
                        order.topupIntentId())).isEqualTo("CAPTURED_POSTED");
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void reconciliationProviderFailureKeepsIntentOpenAndSchedulesRetry() throws Exception {
                User user = createUser("topup-reconcile-retry@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                razorpayGateway.failNextOrderPaymentsFetch();

                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?",
                        String.class,
                        order.topupIntentId())).isEqualTo("ORDER_CREATED");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT reconciliation_last_error_code
                          FROM provider_orders WHERE provider_order_id = ?
                        """, String.class, order.razorpayOrderId())).isEqualTo("PROVIDER_STATUS_UNAVAILABLE");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT reconciliation_lease_owner IS NULL
                           AND reconciliation_lease_until IS NULL
                           AND reconciliation_next_at > now()
                          FROM provider_orders WHERE provider_order_id = ?
                        """, Boolean.class, order.razorpayOrderId())).isTrue();
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("0");
        }

        @Test
        void reconciliationMismatchRequiresReviewWithoutCredit() throws Exception {
                User user = createUser("topup-reconcile-mismatch@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_reconcile_amount_mismatch";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_001, "INR", "captured", true));

                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?",
                        String.class,
                        order.topupIntentId())).isEqualTo("REVIEW_REQUIRED");
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("0");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE' AND source_id = ?
                        """, Long.class, paymentId)).isZero();
        }

        @Test
        void reconciliationHoldsAdditionalCapturedPaymentForReview() throws Exception {
                User user = createUser("topup-reconcile-extra-capture@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String firstPaymentId = "pay_reconcile_first_capture";
                String secondPaymentId = "pay_reconcile_second_capture";
                razorpayGateway.setPaymentsForOrder(order.razorpayOrderId(), List.of(
                        new RazorpayGateway.Payment(
                                firstPaymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true),
                        new RazorpayGateway.Payment(
                                secondPaymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true)));

                razorpayTopupReconciliationJob.reconcileBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?",
                        String.class,
                        order.topupIntentId())).isEqualTo("REVIEW_REQUIRED");
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("250");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE'
                           AND source_id IN (?, ?)
                        """, Long.class, firstPaymentId, secondPaymentId)).isEqualTo(1L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT attempt_status FROM payment_attempts WHERE provider_payment_id = ?
                        """, String.class, secondPaymentId)).isEqualTo("REVIEW_REQUIRED");
        }

        @Test
        void reconciliationAndCheckoutRacePostOneCapture() throws Exception {
                User user = createUser("topup-reconcile-race@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_reconcile_checkout_race";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                String callback = """
                        {"paymentId":"%s","orderId":"%s","signature":"%s"}
                        """.formatted(
                        paymentId,
                        order.razorpayOrderId(),
                        signature(order.razorpayOrderId(), paymentId));
                CountDownLatch start = new CountDownLatch(1);
                ExecutorService executor = Executors.newFixedThreadPool(2);
                try {
                        var checkout = executor.submit(() -> {
                                start.await();
                                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                                .header("Authorization", "Bearer " + token)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(callback))
                                        .andExpect(status().isAccepted())
                                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));
                                return null;
                        });
                        var reconciliation = executor.submit(() -> {
                                start.await();
                                razorpayTopupReconciliationJob.reconcileBatch();
                                return null;
                        });
                        start.countDown();
                        checkout.get(30, TimeUnit.SECONDS);
                        reconciliation.get(30, TimeUnit.SECONDS);
                } finally {
                        executor.shutdownNow();
                }

                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("250");
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void razorpayWebhookRejectsInvalidSignatureAndConflictingEventIdPayload() throws Exception {
                byte[] rawPayload = "{\"event\":\"unknown.event\"}".getBytes(StandardCharsets.UTF_8);

                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", "0".repeat(64))
                                .header("X-Razorpay-Event-Id", "evt_invalid_signature")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isUnauthorized());
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM provider_webhook_inbox WHERE provider_event_id = ?",
                        Long.class,
                        "evt_invalid_signature")).isZero();

                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", webhookSignature(rawPayload))
                                .header("X-Razorpay-Event-Id", "evt_conflict_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isAccepted());

                byte[] changedPayload = "{\"event\":\"unknown.event\",\"changed\":true}"
                        .getBytes(StandardCharsets.UTF_8);
                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", webhookSignature(changedPayload))
                                .header("X-Razorpay-Event-Id", "evt_conflict_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(changedPayload))
                        .andExpect(status().isConflict());

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT conflict_count FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_conflict_12345'
                        """, Integer.class)).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT last_error_code FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_conflict_12345'
                        """, String.class)).isEqualTo("EVENT_ID_PAYLOAD_CONFLICT");

                AdminContext admin = createAdmin("webhook-conflict-admin@example.com");
                long inboxId = jdbcTemplate.queryForObject("""
                        SELECT id FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_conflict_12345'
                        """, Long.class);
                String conflicts = mvc.perform(get("/admin/webhooks/conflicts?limit=100")
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                assertThat(objectMapper.readTree(conflicts).findValuesAsText("eventId"))
                        .contains("evt_conflict_12345");

                mvc.perform(post("/admin/webhooks/inbox/{inboxId}/review-conflict", inboxId)
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"Provider event identifier reused with a conflicting payload",
                                          "evidenceReference":"SEC-NEO-1045"
                                        }
                                        """))
                        .andExpect(status().isOk());

                mvc.perform(get("/admin/webhooks/inbox/{inboxId}/events", inboxId)
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$[0].action").value("CONFLICT_REVIEWED"))
                        .andExpect(jsonPath("$[0].previousAttempts").value(0))
                        .andExpect(jsonPath("$[0].previousConflictCount").value(1));

                byte[] laterConflict = "{\"event\":\"unknown.event\",\"changed\":2}"
                        .getBytes(StandardCharsets.UTF_8);
                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", webhookSignature(laterConflict))
                                .header("X-Razorpay-Event-Id", "evt_conflict_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(laterConflict))
                        .andExpect(status().isConflict());
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT conflict_count FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_conflict_12345'
                        """, Integer.class)).isEqualTo(2);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT conflict_reviewed_at FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_conflict_12345'
                        """, java.time.OffsetDateTime.class)).isNull();
        }

        @Test
        void providerLookupFailureSchedulesWebhookRetry() throws Exception {
                User user = createUser("razorpay-webhook-retry@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                String paymentId = "pay_webhook_retry";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                razorpayGateway.failNextPaymentFetch();
                byte[] rawPayload = capturedPaymentEvent(paymentId, order.razorpayOrderId(), 25_000)
                        .getBytes(StandardCharsets.UTF_8);

                mvc.perform(post("/webhooks/razorpay")
                                .header("X-Razorpay-Signature", webhookSignature(rawPayload))
                                .header("X-Razorpay-Event-Id", "evt_webhook_retry_12345")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawPayload))
                        .andExpect(status().isAccepted());

                razorpayWebhookJob.processBatch();

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_webhook_retry_12345'
                        """, String.class)).isEqualTo("RETRY");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT attempts FROM provider_webhook_inbox
                         WHERE provider_event_id = 'evt_webhook_retry_12345'
                        """, Integer.class)).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM payment_intents WHERE id = ?
                        """, String.class, order.topupIntentId())).isEqualTo("ORDER_CREATED");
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
        void topupOrderIsCreatedServerSideAndIdempotent_withoutChangingWallet() throws Exception {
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
        void unknownOrderRecoveryFindsProviderOrderByReceiptWithoutCreatingAnotherOrder() throws Exception {
                User user = createUser("topup-unknown-recovery@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();
                razorpayGateway.failNextOrderCreationAfterCreate();

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadGateway())
                        .andExpect(jsonPath("$.error.code").value("RAZORPAY_ORDER_UNKNOWN"));

                UUID intentId = jdbcTemplate.queryForObject("""
                        SELECT id FROM payment_intents WHERE user_id = ? AND idempotency_key = ?
                        """, UUID.class, user.getId(), idempotencyKey);
                String receipt = jdbcTemplate.queryForObject("""
                        SELECT 'nb-' || replace(id::text, '-', '')
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId);

                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("ORDER_CREATED");
                String recoveredOrderId = jdbcTemplate.queryForObject("""
                        SELECT provider_order_id FROM provider_orders WHERE payment_intent_id = ?
                        """, String.class, intentId);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT receipt FROM provider_orders WHERE payment_intent_id = ?
                        """, String.class, intentId)).isEqualTo(receipt);

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.razorpayOrderId").value(recoveredOrderId));
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);
                assertThat(razorpayGateway.orderLookups()).isEqualTo(1);

                String paymentId = "pay_recovered_order_capture";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, recoveredOrderId, 25_000, "INR", "captured", true));
                razorpayTopupReconciliationJob.reconcileBatch();
                assertTopupPosted(intentId, paymentId, user.getId(), "250.00", "250.00");
        }

        @Test
        void unknownOrderRecoveryKeepsIntentOpenWhenReceiptIsNotFound() throws Exception {
                User user = createUser("topup-unknown-not-found@example.com");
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
                        .andExpect(status().isBadGateway());

                UUID intentId = jdbcTemplate.queryForObject("""
                        SELECT id FROM payment_intents WHERE user_id = ? AND idempotency_key = ?
                        """, UUID.class, user.getId(), idempotencyKey);
                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("ORDER_UNKNOWN");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT order_recovery_last_error_code
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId)).isEqualTo("ORDER_NOT_FOUND_BY_RECEIPT");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT order_recovery_lease_owner IS NULL
                           AND order_recovery_lease_until IS NULL
                           AND order_recovery_next_at > now()
                          FROM payment_intents WHERE id = ?
                        """, Boolean.class, intentId)).isTrue();
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);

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
        void unknownOrderRecoveryRetriesProviderLookupFailureWithoutCreatingAnotherOrder() throws Exception {
                User user = createUser("topup-unknown-retry@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();
                razorpayGateway.failNextOrderCreationAfterCreate();

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadGateway());

                UUID intentId = jdbcTemplate.queryForObject("""
                        SELECT id FROM payment_intents WHERE user_id = ? AND idempotency_key = ?
                        """, UUID.class, user.getId(), idempotencyKey);
                razorpayGateway.failNextOrderLookup();
                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT order_recovery_last_error_code
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId)).isEqualTo("PROVIDER_STATUS_UNAVAILABLE");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("ORDER_UNKNOWN");

                makeOrderRecoveryDue(intentId);
                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("ORDER_CREATED");
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);
                assertThat(razorpayGateway.orderLookups()).isEqualTo(2);
        }

        @Test
        void unknownOrderRecoveryRequiresReviewForMismatchedOrder() throws Exception {
                User user = createUser("topup-unknown-mismatch@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();
                razorpayGateway.failNextOrderCreationAfterCreate();

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadGateway());

                UUID intentId = jdbcTemplate.queryForObject("""
                        SELECT id FROM payment_intents WHERE user_id = ? AND idempotency_key = ?
                        """, UUID.class, user.getId(), idempotencyKey);
                String receipt = jdbcTemplate.queryForObject("""
                        SELECT 'nb-' || replace(id::text, '-', '')
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId);
                razorpayGateway.setOrdersByReceipt(receipt, List.of(
                        new RazorpayGateway.RecoveredOrder(
                                "order_recovered_wrong_amount", 25_001, "INR", receipt, "created")));

                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("REVIEW_REQUIRED");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT order_recovery_last_error_code
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId)).isEqualTo("PROVIDER_ORDER_MISMATCH");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM provider_orders WHERE payment_intent_id = ?",
                        Long.class,
                        intentId)).isZero();
        }

        @Test
        void unknownOrderRecoveryRequiresReviewForMultipleReceiptMatches() throws Exception {
                User user = createUser("topup-unknown-multiple@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                String idempotencyKey = UUID.randomUUID().toString();
                razorpayGateway.failNextOrderCreationAfterCreate();

                mvc.perform(post("/topups")
                                .header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", idempotencyKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"amountPaise":25000,"currency":"INR"}
                                        """))
                        .andExpect(status().isBadGateway());

                UUID intentId = jdbcTemplate.queryForObject("""
                        SELECT id FROM payment_intents WHERE user_id = ? AND idempotency_key = ?
                        """, UUID.class, user.getId(), idempotencyKey);
                String receipt = jdbcTemplate.queryForObject("""
                        SELECT 'nb-' || replace(id::text, '-', '')
                          FROM payment_intents WHERE id = ?
                        """, String.class, intentId);
                razorpayGateway.setOrdersByReceipt(receipt, List.of(
                        new RazorpayGateway.RecoveredOrder(
                                "order_recovered_1", 25_000, "INR", receipt, "created"),
                        new RazorpayGateway.RecoveredOrder(
                                "order_recovered_2", 25_000, "INR", receipt, "created")));

                razorpayUnknownOrderRecoveryJob.recoverBatch();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM payment_intents WHERE id = ?", String.class, intentId))
                        .isEqualTo("REVIEW_REQUIRED");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM provider_orders WHERE payment_intent_id = ?",
                        Long.class,
                        intentId)).isZero();
                assertThat(razorpayGateway.orderCreations()).isEqualTo(1);
        }

        @Test
        void checkoutVerificationPostsCapturedPaymentOnce() throws Exception {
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
                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(callback))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM payment_attempts WHERE provider_payment_id = ?",
                        Long.class,
                        paymentId)).isEqualTo(1L);
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("350");
                assertTopupPosted(order.topupIntentId(), paymentId, user.getId(), "250.00", "350.00");
        }

        @Test
        void secondCapturedPaymentForPostedIntentRequiresReviewWithoutSecondCredit() throws Exception {
                User user = createUser("topup-second-capture@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);

                verifyCapturedPayment(token, order, "pay_first_capture");
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        "pay_second_capture", order.razorpayOrderId(), 25_000, "INR", "captured", true));

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"paymentId":"pay_second_capture","orderId":"%s","signature":"%s"}
                                        """.formatted(
                                        order.razorpayOrderId(),
                                        signature(order.razorpayOrderId(), "pay_second_capture"))))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("REVIEW_REQUIRED"));

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT attempt_status FROM payment_attempts WHERE provider_payment_id = 'pay_second_capture'
                        """, String.class)).isEqualTo("REVIEW_REQUIRED");
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("250");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE'
                           AND source_id = 'pay_first_capture'
                        """, Long.class)).isEqualTo(1L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE'
                           AND source_id = 'pay_second_capture'
                        """, Long.class)).isZero();
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM outbox_events
                         WHERE event_type = 'TOPUP_COMPLETED'
                           AND payload ->> 'intentId' = ?
                        """, Long.class, order.topupIntentId().toString())).isEqualTo(1L);
        }

        @Test
        void capturedPaymentIsPostedToFrozenWalletWithoutActivatingIt() throws Exception {
                User user = createUser("topup-frozen-wallet@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                Wallet wallet = walletRepository.findByUserId(user.getId()).orElseThrow();
                wallet.freeze();
                walletRepository.save(wallet);
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        "pay_frozen_wallet", order.razorpayOrderId(), 25_000, "INR", "captured", true));

                mvc.perform(post("/topups/{id}/verify", order.topupIntentId())
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"paymentId":"pay_frozen_wallet","orderId":"%s","signature":"%s"}
                                        """.formatted(
                                        order.razorpayOrderId(),
                                        signature(order.razorpayOrderId(), "pay_frozen_wallet"))))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));

                Wallet frozenWallet = walletRepository.findByUserId(user.getId()).orElseThrow();
                assertThat(frozenWallet.getBalance()).isEqualByComparingTo("250");
                assertThat(frozenWallet.isActive()).isFalse();
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE'
                           AND source_id = 'pay_frozen_wallet'
                        """, Long.class)).isEqualTo(1L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT attempt_status FROM payment_attempts WHERE provider_payment_id = 'pay_frozen_wallet'
                        """, String.class)).isEqualTo("CAPTURED");
        }

        @Test
        void adminCanDismissTopupReviewWithoutChangingFinancialState() throws Exception {
                User user = createUser("topup-review-queue@example.com");
                String userToken = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(userToken, UUID.randomUUID().toString(), 25_000);
                paymentIntentPersistence.markReviewRequired(
                        order.topupIntentId(),
                        "Provider capture evidence requires operator review");

                AdminContext admin = createAdmin("topup-review-admin@example.com");
                assertThat(hasOpenReviewCase(admin.token(), order.topupIntentId())).isTrue();

                mvc.perform(post("/admin/topups/review/{intentId}/dismiss", order.topupIntentId())
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"Provider records were reviewed; no posting is authorized",
                                          "evidenceReference":"INC-NEO-1042"
                                        }
                                        """))
                        .andExpect(status().isOk());

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM payment_intents WHERE id = ?
                        """, String.class, order.topupIntentId())).isEqualTo("REVIEW_REQUIRED");
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("0");
                assertThat(hasOpenReviewCase(admin.token(), order.topupIntentId())).isFalse();

                mvc.perform(get("/admin/topups/review/{intentId}/events", order.topupIntentId())
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$[0].action").value("OPENED"))
                        .andExpect(jsonPath("$[1].action").value("DISMISSED_WITH_REASON"))
                        .andExpect(jsonPath("$[1].actorUserId").value(admin.user().getId()))
                        .andExpect(jsonPath("$[1].evidenceReference").value("INC-NEO-1042"));

                mvc.perform(post("/admin/topups/review/{intentId}/dismiss", order.topupIntentId())
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"Repeated dismissal must be rejected",
                                          "evidenceReference":"INC-NEO-1042"
                                        }
                                        """))
                        .andExpect(status().isConflict());
        }

        @Test
        void adminCanReplayOrDismissWebhookDeadLettersWithAudit() throws Exception {
                AdminContext admin = createAdmin("webhook-review-admin@example.com");
                long replayInboxId = insertDeadLetter("evt_admin_replay_001", 3);
                long dismissInboxId = insertDeadLetter("evt_admin_dismiss_001", 2);

                String deadLetters = mvc.perform(get("/admin/webhooks/dead-letters?limit=100")
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                JsonNode listedEvents = objectMapper.readTree(deadLetters);
                assertThat(listedEvents.findValuesAsText("eventId"))
                        .contains("evt_admin_replay_001", "evt_admin_dismiss_001");
                assertThat(listedEvents.findValues("rawPayload")).isEmpty();

                mvc.perform(post("/admin/webhooks/inbox/{inboxId}/replay", replayInboxId)
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"Provider evidence verified; request safe inbox replay",
                                          "evidenceReference":"INC-NEO-1043"
                                        }
                                        """))
                        .andExpect(status().isOk());

                mvc.perform(post("/admin/webhooks/inbox/{inboxId}/dismiss", dismissInboxId)
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"Event was reviewed and no further processing is warranted",
                                          "evidenceReference":"INC-NEO-1044"
                                        }
                                        """))
                        .andExpect(status().isOk());

                assertThat(jdbcTemplate.queryForMap("""
                        SELECT status, attempts FROM provider_webhook_inbox WHERE id = ?
                        """, replayInboxId))
                        .containsEntry("status", "RETRY")
                        .containsEntry("attempts", 0);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM provider_webhook_inbox WHERE id = ?
                        """, String.class, dismissInboxId)).isEqualTo("DISMISSED");

                mvc.perform(get("/admin/webhooks/inbox/{inboxId}/events", replayInboxId)
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$[0].actorUserId").value(admin.user().getId()))
                        .andExpect(jsonPath("$[0].action").value("REPLAY_REQUESTED"))
                        .andExpect(jsonPath("$[0].evidenceReference").value("INC-NEO-1043"))
                        .andExpect(jsonPath("$[0].previousAttempts").value(3));
                mvc.perform(get("/admin/webhooks/inbox/{inboxId}/events", dismissInboxId)
                                .header("Authorization", "Bearer " + admin.token()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$[0].action").value("DISMISSED_WITH_REASON"))
                        .andExpect(jsonPath("$[0].previousAttempts").value(2));

                mvc.perform(post("/admin/webhooks/inbox/{inboxId}/replay", replayInboxId)
                                .header("Authorization", "Bearer " + admin.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "reason":"A repeated replay must be rejected",
                                          "evidenceReference":"INC-NEO-1043"
                                        }
                                        """))
                        .andExpect(status().isConflict());
        }

        @Test
        void webhookAndTopupReviewEndpointsRequireAdminRole() throws Exception {
                User user = createUser("regular-user-admin-route@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());

                mvc.perform(get("/admin/webhooks/dead-letters")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isForbidden());
                mvc.perform(get("/admin/topups/review-required")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isForbidden());
                mvc.perform(get("/admin/topups/capture-repairs")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isForbidden());
        }

        @Test
        void captureRepairRequiresDistinctAdminAndPostsOnlyProviderVerifiedCapture() throws Exception {
                User user = createUser("topup-capture-repair@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                paymentIntentPersistence.markReviewRequired(
                        order.topupIntentId(), "Captured payment could not be safely matched");

                String paymentId = "pay_test_capture_repair";
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
                AdminContext maker = createAdmin("topup-repair-maker@example.com");
                AdminContext checker = createAdmin("topup-repair-checker@example.com");

                String requestBody = mvc.perform(post(
                                "/admin/topups/review/{intentId}/capture-repair-requests",
                                order.topupIntentId())
                                .header("Authorization", "Bearer " + maker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "paymentId":"%s",
                                          "reason":"Provider capture is confirmed but posting is missing",
                                          "evidenceReference":"INC-NEO-REPAIR-01"
                                        }
                                        """.formatted(paymentId)))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("PENDING"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                long requestId = objectMapper.readTree(requestBody).path("id").asLong();

                mvc.perform(post("/admin/topups/capture-repairs/{requestId}/approve", requestId)
                                .header("Authorization", "Bearer " + maker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Maker cannot approve the same repair request"}
                                        """))
                        .andExpect(status().isForbidden());
                assertThat(razorpayGateway.paymentFetches()).isZero();
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("100");

                mvc.perform(post("/admin/topups/capture-repairs/{requestId}/approve", requestId)
                                .header("Authorization", "Bearer " + checker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Provider evidence and intent snapshot were independently checked"}
                                        """))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("APPROVED"))
                        .andExpect(jsonPath("$.resultingJournalTransactionId").isNumber());

                assertThat(razorpayGateway.paymentFetches()).isEqualTo(1);
                assertTopupPosted(
                        order.topupIntentId(), paymentId, user.getId(), "250.00", "350.00");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM payment_attempts
                         WHERE payment_intent_id = ?
                           AND provider_payment_id = ?
                           AND checkout_signature_verified = FALSE
                           AND attempt_status = 'CAPTURED'
                        """, Long.class, order.topupIntentId(), paymentId)).isEqualTo(1L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM topup_capture_repair_events WHERE request_id = ?
                        """, Long.class, requestId)).isEqualTo(2L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM topup_capture_repair_events
                         WHERE request_id = ?
                           AND action = 'APPROVED'
                           AND actor_user_id = ?
                           AND resulting_journal_transaction_id IS NOT NULL
                        """, Long.class, requestId, checker.user().getId())).isEqualTo(1L);
        }

        @Test
        void captureRepairProviderMismatchLeavesRequestPendingAndDoesNotCreditWallet() throws Exception {
                User user = createUser("topup-capture-repair-mismatch@example.com");
                walletService.creditWallet(user.getId(), new BigDecimal("100"));
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                paymentIntentPersistence.markReviewRequired(
                        order.topupIntentId(), "Capture requires manual evidence review");
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        "pay_test_repair_mismatch",
                        order.razorpayOrderId(),
                        25_001,
                        "INR",
                        "captured",
                        true));
                AdminContext maker = createAdmin("topup-repair-mismatch-maker@example.com");
                AdminContext checker = createAdmin("topup-repair-mismatch-checker@example.com");

                String body = mvc.perform(post(
                                "/admin/topups/review/{intentId}/capture-repair-requests",
                                order.topupIntentId())
                                .header("Authorization", "Bearer " + maker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "paymentId":"pay_test_repair_mismatch",
                                          "reason":"Investigate a captured provider payment",
                                          "evidenceReference":"INC-NEO-REPAIR-02"
                                        }
                                        """))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                long requestId = objectMapper.readTree(body).path("id").asLong();

                mvc.perform(post("/admin/topups/capture-repairs/{requestId}/approve", requestId)
                                .header("Authorization", "Bearer " + checker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"The payment amount does not match the stored intent"}
                                        """))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code")
                                .value("TOPUP_REPAIR_PROVIDER_EVIDENCE_MISMATCH"));

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM topup_capture_repair_requests WHERE id = ?
                        """, String.class, requestId)).isEqualTo("PENDING");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT status FROM payment_intents WHERE id = ?
                        """, String.class, order.topupIntentId())).isEqualTo("REVIEW_REQUIRED");
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM payment_attempts WHERE payment_intent_id = ?
                        """, Long.class, order.topupIntentId())).isZero();
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("100");
        }

        @Test
        void captureRepairRejectsIntentThatAlreadyHasPaymentAttempts() throws Exception {
                User user = createUser("topup-capture-repair-existing-attempt@example.com");
                String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());
                TopupOrderResponse order = createOrder(token, UUID.randomUUID().toString(), 25_000);
                paymentIntentPersistence.markReviewRequired(
                        order.topupIntentId(), "Multiple capture attempts need manual review");
                jdbcTemplate.update("""
                        INSERT INTO payment_attempts (
                            payment_intent_id, provider_order_id, provider_payment_id,
                            amount_paise, currency, attempt_status, provider_status,
                            checkout_signature_verified, provider_status_checked_at
                        )
                        SELECT ?, po.id, 'pay_test_existing_repair_attempt',
                               25000, 'INR', 'FAILED', 'failed', FALSE, now()
                          FROM provider_orders po
                         WHERE po.payment_intent_id = ?
                        """, order.topupIntentId(), order.topupIntentId());
                AdminContext maker = createAdmin("topup-repair-existing-maker@example.com");

                mvc.perform(post(
                                "/admin/topups/review/{intentId}/capture-repair-requests",
                                order.topupIntentId())
                                .header("Authorization", "Bearer " + maker.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "paymentId":"pay_test_another_capture",
                                          "reason":"Inspect existing payment attempt history",
                                          "evidenceReference":"INC-NEO-REPAIR-03"
                                        }
                                        """))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code")
                                .value("TOPUP_ALREADY_HAS_PAYMENT_ATTEMPTS"));

                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM topup_capture_repair_requests WHERE payment_intent_id = ?
                        """, Long.class, order.topupIntentId())).isZero();
                assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("0");
        }

        private void verifyCapturedPayment(String token, TopupOrderResponse order, String paymentId)
                throws Exception {
                razorpayGateway.setPayment(new RazorpayGateway.Payment(
                        paymentId, order.razorpayOrderId(), 25_000, "INR", "captured", true));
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
                        .andExpect(jsonPath("$.status").value("CAPTURED_POSTED"));
        }

        private void assertTopupPosted(
                        UUID intentId,
                        String paymentId,
                        Long userId,
                        String amount,
                        String expectedBalance) {
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM journal_transactions
                         WHERE source_type = 'RAZORPAY_CAPTURE' AND source_id = ?
                        """, Long.class, paymentId)).isEqualTo(1L);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT SUM(jl.debit_amount)
                          FROM journal_transactions jt
                          JOIN journal_lines jl ON jl.journal_transaction_id = jt.id
                          JOIN chart_of_accounts coa ON coa.id = jl.account_id
                         WHERE jt.source_type = 'RAZORPAY_CAPTURE'
                           AND jt.source_id = ?
                           AND coa.account_code = 'PROCESSOR_CLEARING_RECEIVABLE'
                        """, BigDecimal.class, paymentId)).isEqualByComparingTo(amount);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT SUM(jl.credit_amount)
                          FROM journal_transactions jt
                          JOIN journal_lines jl ON jl.journal_transaction_id = jt.id
                          JOIN chart_of_accounts coa ON coa.id = jl.account_id
                         WHERE jt.source_type = 'RAZORPAY_CAPTURE'
                           AND jt.source_id = ?
                           AND coa.account_code = 'WALLET_LIABILITY'
                        """, BigDecimal.class, paymentId)).isEqualByComparingTo(amount);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT balance FROM wallet_balance_projections
                         WHERE wallet_id = (SELECT id FROM wallets WHERE user_id = ?)
                        """, BigDecimal.class, userId)).isEqualByComparingTo(expectedBalance);
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM outbox_events
                         WHERE event_type = 'TOPUP_COMPLETED'
                           AND payload ->> 'intentId' = ?
                        """, Long.class, intentId.toString())).isEqualTo(1L);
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

        private void makeReconciliationDue(String orderId) {
                jdbcTemplate.update("""
                        UPDATE provider_orders SET reconciliation_next_at = now()
                         WHERE provider_order_id = ?
                        """, orderId);
        }

        private void makeOrderRecoveryDue(UUID intentId) {
                jdbcTemplate.update("""
                        UPDATE payment_intents SET order_recovery_next_at = now() WHERE id = ?
                        """, intentId);
        }

        private User createUser(String email) {
                User user = User.createWithEmail(email, "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());
                return user;
        }

        private AdminContext createAdmin(String email) {
                User admin = createUser(email);
                jdbcTemplate.update("""
                        INSERT INTO user_roles (user_id, role, grant_reason)
                        VALUES (?, 'ADMIN', 'Test-only seeded administrator role')
                        """, admin.getId());
                return new AdminContext(
                        admin,
                        jwtProvider.createToken(admin.getId(), admin.getEmail(), admin.getTier()));
        }

        private boolean hasOpenReviewCase(String token, UUID intentId) throws Exception {
                String body = mvc.perform(get("/admin/topups/review-required?limit=100")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                return objectMapper.readTree(body)
                        .findValuesAsText("intentId")
                        .contains(intentId.toString());
        }

        private long insertDeadLetter(String eventId, int attempts) {
                return jdbcTemplate.queryForObject("""
                        INSERT INTO provider_webhook_inbox (
                            provider, provider_event_id, event_type, payload_sha256,
                            raw_payload, signature_verified, status, attempts,
                            last_error_code, last_error_at
                        )
                        VALUES (
                            'RAZORPAY', ?, 'payment.captured', ?,
                            ?, true, 'DEAD_LETTER', ?, 'MAX_ATTEMPTS', now()
                        )
                        RETURNING id
                        """,
                        Long.class,
                        eventId,
                        "a".repeat(64),
                        "{}".getBytes(StandardCharsets.UTF_8),
                        attempts);
        }

        private record AdminContext(User user, String token) {
        }

        private static String signature(String orderId, String paymentId) throws Exception {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(
                        "test-razorpay-key-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                return java.util.HexFormat.of().formatHex(mac.doFinal(
                        (orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8)));
        }

        private static String webhookSignature(byte[] rawPayload) throws Exception {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(
                        "test-webhook-secret-must-be-at-least-32-bytes".getBytes(StandardCharsets.UTF_8),
                        "HmacSHA256"));
                return java.util.HexFormat.of().formatHex(mac.doFinal(rawPayload));
        }

        private static String capturedPaymentEvent(String paymentId, String orderId, long amountPaise) {
                return """
                        {"entity":"event","event":"payment.captured","contains":["payment"],"payload":{"payment":{"entity":{"id":"%s","order_id":"%s","amount":%d,"currency":"INR","status":"captured","captured":true}}}}
                        """.formatted(paymentId, orderId, amountPaise);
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
                private final AtomicInteger orderPaymentListFetches = new AtomicInteger();
                private final AtomicInteger orderLookups = new AtomicInteger();
                private final AtomicReference<Payment> payment = new AtomicReference<>();
                private final ConcurrentMap<String, CopyOnWriteArrayList<Payment>> paymentsByOrder =
                                new ConcurrentHashMap<>();
                private final ConcurrentMap<String, CopyOnWriteArrayList<RecoveredOrder>> ordersByReceipt =
                                new ConcurrentHashMap<>();
                private volatile boolean failOrderCreation;
                private volatile boolean failOrderCreationAfterCreate;
                private volatile boolean failPaymentFetch;
                private volatile boolean failOrderPaymentsFetch;
                private volatile boolean failOrderLookup;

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
                        Order order = new Order(
                                "order_test_" + UUID.randomUUID().toString().replace("-", ""),
                                amountPaise,
                                currency,
                                "created");
                        ordersByReceipt.computeIfAbsent(
                                        receipt, ignored -> new CopyOnWriteArrayList<>())
                                        .add(new RecoveredOrder(
                                                order.id(), amountPaise, currency, receipt, order.status()));
                        if (failOrderCreationAfterCreate) {
                                failOrderCreationAfterCreate = false;
                                throw new RazorpayGatewayException("Simulated lost order creation response");
                        }
                        return order;
                }

                @Override
                public Payment fetchPayment(String paymentId) {
                        paymentFetches.incrementAndGet();
                        if (failPaymentFetch) {
                                failPaymentFetch = false;
                                throw new RazorpayGatewayException("Simulated provider status failure");
                        }
                        Payment current = payment.get();
                        if (current == null || !current.id().equals(paymentId)) {
                                throw new IllegalStateException("Unexpected fake payment lookup");
                        }
                        return current;
                }

                @Override
                public List<Payment> fetchPaymentsForOrder(String orderId) {
                        orderPaymentListFetches.incrementAndGet();
                        if (failOrderPaymentsFetch) {
                                failOrderPaymentsFetch = false;
                                throw new RazorpayGatewayException("Simulated order payment lookup failure");
                        }
                        List<Payment> payments = paymentsByOrder.get(orderId);
                        return payments == null ? List.of() : List.copyOf(payments);
                }

                @Override
                public List<RecoveredOrder> fetchOrdersByReceipt(String receipt) {
                        orderLookups.incrementAndGet();
                        if (failOrderLookup) {
                                failOrderLookup = false;
                                throw new RazorpayGatewayException("Simulated order lookup failure");
                        }
                        List<RecoveredOrder> orders = ordersByReceipt.get(receipt);
                        return orders == null ? List.of() : List.copyOf(orders);
                }

                void setPayment(Payment value) {
                        payment.set(value);
                        paymentsByOrder.computeIfAbsent(
                                        value.orderId(), ignored -> new CopyOnWriteArrayList<>())
                                        .add(value);
                }

                void setPaymentsForOrder(String orderId, List<Payment> values) {
                        paymentsByOrder.put(orderId, new CopyOnWriteArrayList<>(values));
                }

                void setOrdersByReceipt(String receipt, List<RecoveredOrder> values) {
                        ordersByReceipt.put(receipt, new CopyOnWriteArrayList<>(values));
                }

                int orderCreations() {
                        return orderCreationCount.get();
                }

                int paymentFetches() {
                        return paymentFetches.get();
                }

                int orderPaymentListFetches() {
                        return orderPaymentListFetches.get();
                }

                int orderLookups() {
                        return orderLookups.get();
                }

                void failNextOrderCreation() {
                        failOrderCreation = true;
                }

                void failNextOrderCreationAfterCreate() {
                        failOrderCreationAfterCreate = true;
                }

                void failNextPaymentFetch() {
                        failPaymentFetch = true;
                }

                void failNextOrderPaymentsFetch() {
                        failOrderPaymentsFetch = true;
                }

                void failNextOrderLookup() {
                        failOrderLookup = true;
                }

                void reset() {
                        orderCreationCount.set(0);
                        paymentFetches.set(0);
                        orderPaymentListFetches.set(0);
                        orderLookups.set(0);
                        payment.set(null);
                        paymentsByOrder.clear();
                        ordersByReceipt.clear();
                        failOrderCreation = false;
                        failOrderCreationAfterCreate = false;
                        failPaymentFetch = false;
                        failOrderPaymentsFetch = false;
                        failOrderLookup = false;
                }
        }
}
