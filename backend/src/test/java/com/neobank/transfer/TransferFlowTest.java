package com.neobank.transfer;

import com.neobank.auth.security.JwtProvider;
import com.neobank.ledger.service.JournalReconciliationService;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class TransferFlowTest {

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
        JwtProvider jwtProvider;
        @Autowired
        JdbcTemplate jdbcTemplate;
        @Autowired
        JournalReconciliationService journalReconciliationService;

        @Test
        void transfer_movesFundsBetweenWallets() throws Exception {

                User sender = User.createWithEmail("sender@example.com", "hash");
                userRepository.save(sender);
                walletService.createWalletIfAbsent(sender.getId());
                walletService.creditWallet(sender.getId(), new BigDecimal("1000"));

                User receiver = User.createWithEmail("receiver@example.com", "hash");
                userRepository.save(receiver);
                walletService.createWalletIfAbsent(receiver.getId());
                walletService.creditWallet(receiver.getId(), new BigDecimal("100"));

                String token = jwtProvider.createToken(
                                sender.getId(), sender.getEmail(), sender.getTier());

                mvc.perform(post("/transfer")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {"receiverId":%d,"amount":200,"idempotencyKey":"tx-test-1"}
                                                """.formatted(receiver.getId())))
                                .andExpect(status().isOk());

                Wallet updatedSender = walletRepository.findByUserId(sender.getId()).orElseThrow();
                Wallet updatedReceiver = walletRepository.findByUserId(receiver.getId()).orElseThrow();

                assertThat(updatedSender.getBalance()).isEqualByComparingTo("800");
                assertThat(updatedReceiver.getBalance()).isEqualByComparingTo("300");

                var journalBalance = jdbcTemplate.queryForMap("""
                                SELECT SUM(debit_amount) AS debits, SUM(credit_amount) AS credits
                                FROM journal_lines jl
                                JOIN journal_transactions jt ON jt.id = jl.journal_transaction_id
                                WHERE jt.source_type = 'P2P_TRANSFER' AND jt.source_id = 'tx-test-1'
                                """);
                assertThat((BigDecimal) journalBalance.get("debits")).isEqualByComparingTo("200");
                assertThat((BigDecimal) journalBalance.get("credits")).isEqualByComparingTo("200");
                assertThat(jdbcTemplate.queryForObject(
                                "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                                BigDecimal.class,
                                updatedSender.getId()))
                                .isEqualByComparingTo("800");
                assertThat(jdbcTemplate.queryForObject(
                                "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                                BigDecimal.class,
                                updatedReceiver.getId()))
                                .isEqualByComparingTo("300");

                var journalAudit = journalReconciliationService.inspect();
                assertThat(journalAudit.trialBalanceBalanced()).isTrue();
                assertThat(journalAudit.unbalancedTransactions()).isZero();
                assertThat(journalAudit.walletMismatches()).isEmpty();
        }

        @Test
        void reconciliationReportsProjectionMismatch_withoutChangingBalances() {
                User user = User.createWithEmail("journal-reconcile@example.com", "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());
                walletService.creditWallet(user.getId(), new BigDecimal("50"));
                Wallet wallet = walletRepository.findByUserId(user.getId()).orElseThrow();

                jdbcTemplate.update(
                                "UPDATE wallet_balance_projections SET balance = 49 WHERE wallet_id = ?",
                                wallet.getId());

                try {
                        var journalAudit = journalReconciliationService.inspect();

                        assertThat(journalAudit.trialBalanceBalanced()).isTrue();
                        assertThat(journalAudit.walletMismatches())
                                        .singleElement()
                                        .satisfies(mismatch -> {
                                                assertThat(mismatch.walletId()).isEqualTo(wallet.getId());
                                                assertThat(mismatch.walletBalance()).isEqualByComparingTo("50");
                                                assertThat(mismatch.projectionBalance()).isEqualByComparingTo("49");
                                                assertThat(mismatch.journalBalance()).isEqualByComparingTo("50");
                                        });
                        assertThat(jdbcTemplate.queryForObject(
                                        "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                                        BigDecimal.class,
                                        wallet.getId()))
                                        .isEqualByComparingTo("49");
                } finally {
                        jdbcTemplate.update(
                                        "UPDATE wallet_balance_projections SET balance = 50 WHERE wallet_id = ?",
                                        wallet.getId());
                }
        }

        @Test
        void journalRejectsAnUnbalancedTransaction() {
                String sourceId = UUID.randomUUID().toString();

                assertThatThrownBy(() -> jdbcTemplate.update("""
                                INSERT INTO journal_transactions (source_type, source_id, description)
                                VALUES ('TEST', ?, 'Unbalanced journal test')
                                """, sourceId))
                                .hasMessageContaining("unbalanced journal");
        }
}