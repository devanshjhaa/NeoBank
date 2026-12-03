package com.neobank.payout;

import com.neobank.auth.security.JwtProvider;
import com.neobank.jobs.payout.PayoutSweeperJob;
import com.neobank.payout.repository.PayoutRepository;
import com.neobank.user.entity.User;
import com.neobank.user.repository.UserRepository;
import com.neobank.wallet.entity.Wallet;
import com.neobank.wallet.repository.WalletRepository;
import com.neobank.wallet.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class PayoutFlowTest {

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
    PayoutRepository payoutRepository;
    @Autowired
    PayoutSweeperJob payoutSweeperJob;
    @Autowired
    JwtProvider jwtProvider;
    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void requestPayoutIsRetired_withoutCreatingPayoutOrDebitingWallet() throws Exception {
        User user = createUser("payout-disabled@example.com");
        walletService.creditWallet(user.getId(), new BigDecimal("1000"));
        String idempotencyKey = UUID.randomUUID().toString();
        String token = jwtProvider.createToken(user.getId(), user.getEmail(), user.getTier());

        mvc.perform(post("/payout")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bankAccountId":1,"amount":300,"idempotencyKey":"%s"}
                                """.formatted(idempotencyKey)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("PAYOUT_FLOW_RETIRED"));

        Wallet updated = walletRepository.findByUserId(user.getId()).orElseThrow();
        assertThat(updated.getBalance()).isEqualByComparingTo("1000");
        assertThat(payoutRepository.findByIdempotencyKey(idempotencyKey)).isEmpty();
    }

    @Test
    void payoutWebhooksAreRetired() throws Exception {
        mvc.perform(post("/webhooks/payout/success"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("PAYOUT_WEBHOOK_RETIRED"));

        mvc.perform(post("/webhooks/payout/fail"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("PAYOUT_WEBHOOK_RETIRED"));
    }

    @Test
    void stalePayoutBecomesUnknown_withoutCreditingWallet() throws Exception {
        User user = createUser("payout-timeout@example.com");
        walletService.creditWallet(user.getId(), new BigDecimal("1000"));
        walletService.debitWallet(user.getId(), new BigDecimal("300"));
        Long bankAccountId = jdbcTemplate.queryForObject(
                """
                        INSERT INTO bank_accounts (user_id, account_number, ifsc_code, holder_name, verified)
                        VALUES (?, '1234567890', 'SBIN0001234', 'Test User', true)
                        RETURNING id
                        """,
                Long.class,
                user.getId());
        String idempotencyKey = UUID.randomUUID().toString();
        Long payoutId = jdbcTemplate.queryForObject(
                """
                        INSERT INTO payouts (user_id, bank_account_id, amount, status, idempotency_key,
                                             created_at, updated_at)
                        VALUES (?, ?, 300.00, 'PROCESSING', ?, now() - interval '31 minutes',
                                now() - interval '31 minutes')
                        RETURNING id
                        """,
                Long.class,
                user.getId(),
                bankAccountId,
                idempotencyKey);

        payoutSweeperJob.sweep();

        assertThat(payoutRepository.findById(payoutId).orElseThrow().getStatus()).isEqualTo("UNKNOWN");

        mvc.perform(post("/webhooks/payout/fail")
                        .param("payoutId", payoutId.toString())
                        .header("X-Webhook-Signature", "legacy-signature"))
                .andExpect(status().isGone());

        assertThat(payoutRepository.findById(payoutId).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
        Wallet updated = walletRepository.findByUserId(user.getId()).orElseThrow();
        assertThat(updated.getBalance()).isEqualByComparingTo("700");
    }

    private User createUser(String email) {
        User user = User.createWithEmail(email, "hash");
        userRepository.save(user);
        walletService.createWalletIfAbsent(user.getId());
        return user;
    }
}
