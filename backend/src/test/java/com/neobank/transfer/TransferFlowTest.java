package com.neobank.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.auth.security.JwtProvider;
import com.neobank.common.exception.ApiException;
import com.neobank.jobs.reconciliation.ReconciliationJob;
import com.neobank.ledger.service.JournalReconciliationCaseService;
import com.neobank.ledger.service.JournalReconciliationService;
import com.neobank.transfer.entity.Transaction;
import com.neobank.transfer.service.TransferService;
import com.neobank.user.entity.User;
import com.neobank.user.repository.UserRepository;
import com.neobank.wallet.entity.Wallet;
import com.neobank.wallet.repository.WalletRepository;
import com.neobank.wallet.service.WalletService;
import org.junit.jupiter.api.AfterEach;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
        @Autowired
        JournalReconciliationCaseService journalReconciliationCaseService;
        @Autowired
        ReconciliationJob reconciliationJob;
        @Autowired
        TransferService transferService;
        private final List<Long> reconciliationTestWalletIds = new ArrayList<>();

        @AfterEach
        void restoreReconciliationTestWallets() {
                for (Long walletId : reconciliationTestWalletIds) {
                        BigDecimal journalBalance = jdbcTemplate.queryForObject("""
                                SELECT COALESCE(SUM(jl.credit_amount - jl.debit_amount), 0)
                                  FROM journal_lines jl
                                  JOIN chart_of_accounts coa ON coa.id = jl.account_id
                                 WHERE jl.wallet_id = ? AND coa.account_code = 'WALLET_LIABILITY'
                                """, BigDecimal.class, walletId);
                        jdbcTemplate.update("UPDATE wallets SET balance = ? WHERE id = ?", journalBalance, walletId);
                        jdbcTemplate.update("""
                                UPDATE wallet_balance_projections SET balance = ?
                                 WHERE wallet_id = ?
                                """, journalBalance, walletId);
                }
                reconciliationTestWalletIds.clear();
        }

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

                Long transferId = jdbcTemplate.queryForObject(
                                "SELECT id FROM transactions WHERE sender_id = ? AND idempotency_key = ?",
                                Long.class,
                                sender.getId(),
                                "tx-test-1");
                var journalBalance = jdbcTemplate.queryForMap("""
                                SELECT SUM(debit_amount) AS debits, SUM(credit_amount) AS credits
                                FROM journal_lines jl
                                JOIN journal_transactions jt ON jt.id = jl.journal_transaction_id
                                WHERE jt.source_type = 'P2P_TRANSFER' AND jt.source_id = ?
                                """, sender.getId() + ":" + transferId);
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
        void reconciliationPersistsOneOpenCaseAndTracksRepeatedObservations() {
                User user = createWalletUser("journal-case@example.com", "50");
                Wallet wallet = walletRepository.findByUserId(user.getId()).orElseThrow();
                String caseKey = "WALLET:" + wallet.getId() + ":BALANCE_MISMATCH";

                jdbcTemplate.update(
                        "UPDATE wallet_balance_projections SET balance = 49 WHERE wallet_id = ?",
                        wallet.getId());

                try {
                        reconciliationJob.reconcile();
                        reconciliationJob.reconcile();

                        var reconciliationCase = jdbcTemplate.queryForMap("""
                                        SELECT status, occurrence_count, wallet_balance,
                                               projection_balance, journal_balance
                                          FROM journal_reconciliation_cases
                                         WHERE case_key = ?
                                        """, caseKey);
                        assertThat(reconciliationCase.get("status")).isEqualTo("OPEN");
                        assertThat(reconciliationCase.get("occurrence_count")).isEqualTo(2L);
                        assertThat((BigDecimal) reconciliationCase.get("wallet_balance"))
                                .isEqualByComparingTo("50");
                        assertThat((BigDecimal) reconciliationCase.get("projection_balance"))
                                .isEqualByComparingTo("49");
                        assertThat((BigDecimal) reconciliationCase.get("journal_balance"))
                                .isEqualByComparingTo("50");
                        assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("50");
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
        void projectionRebuildRequiresDifferentAdminAndPreservesWalletBalance() throws Exception {
                User walletUser = createWalletUser("reconciliation-rebuild@example.com", "50");
                Wallet wallet = walletRepository.findByUserId(walletUser.getId()).orElseThrow();
                reconciliationTestWalletIds.add(wallet.getId());
                jdbcTemplate.update(
                        "UPDATE wallet_balance_projections SET balance = 49 WHERE wallet_id = ?",
                        wallet.getId());
                reconciliationJob.reconcile();
                Long caseId = reconciliationCaseId(wallet.getId());

                User maker = createAdminUser("reconciliation-maker@example.com");
                User checker = createAdminUser("reconciliation-checker@example.com");
                String makerToken = jwtProvider.createToken(maker.getId(), maker.getEmail(), maker.getTier());
                String checkerToken = jwtProvider.createToken(checker.getId(), checker.getEmail(), checker.getTier());
                String normalUserToken = jwtProvider.createToken(
                        walletUser.getId(), walletUser.getEmail(), walletUser.getTier());

                mvc.perform(get("/admin/reconciliation/cases")
                                .header("Authorization", "Bearer " + normalUserToken))
                        .andExpect(status().isForbidden());
                mvc.perform(get("/admin/reconciliation/cases")
                                .header("Authorization", "Bearer "
                                        + jwtProvider.createToken(
                                                walletUser.getId(), walletUser.getEmail(), "ADMIN")))
                        .andExpect(status().isForbidden());

                String actionResponse = mvc.perform(post(
                                "/admin/reconciliation/cases/{caseId}/projection-rebuild-requests", caseId)
                                .header("Authorization", "Bearer " + makerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Projection differs from the balanced wallet journal.","evidenceReference":"audit:case-%d"}
                                        """.formatted(caseId)))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("PENDING"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                long actionId = new ObjectMapper().readTree(actionResponse).path("id").asLong();

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                        BigDecimal.class,
                        wallet.getId())).isEqualByComparingTo("49");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM journal_reconciliation_cases WHERE id = ?",
                        String.class,
                        caseId)).isEqualTo("IN_REVIEW");

                mvc.perform(post("/admin/reconciliation/actions/{actionId}/approve", actionId)
                                .header("Authorization", "Bearer " + makerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Maker cannot approve own request."}
                                        """))
                        .andExpect(status().isForbidden());

                mvc.perform(post("/admin/reconciliation/actions/{actionId}/approve", actionId)
                                .header("Authorization", "Bearer " + checkerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Verified journal and wallet agree with source records."}
                                        """))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("APPROVED"))
                        .andExpect(jsonPath("$.projectionBalanceAfter").value(50.0));

                assertThat(walletRepository.findByUserId(walletUser.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("50");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                        BigDecimal.class,
                        wallet.getId())).isEqualByComparingTo("50");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM journal_reconciliation_cases WHERE id = ?",
                        String.class,
                        caseId)).isEqualTo("RESOLVED");
                assertThat(jdbcTemplate.queryForList("""
                        SELECT event_type FROM reconciliation_case_action_events
                         WHERE action_id = ? ORDER BY id
                        """, String.class, actionId)).containsExactly("REQUESTED", "APPROVED");
                assertThatThrownBy(() -> jdbcTemplate.update("""
                        UPDATE reconciliation_case_action_events
                           SET reason = 'attempted history rewrite'
                         WHERE action_id = ?
                        """, actionId))
                        .hasMessageContaining("reconciliation action events are immutable");
        }

        @Test
        void projectionRebuildIsBlockedWhenWalletAndJournalDisagree() throws Exception {
                User walletUser = createWalletUser("reconciliation-wallet-mismatch@example.com", "50");
                Wallet wallet = walletRepository.findByUserId(walletUser.getId()).orElseThrow();
                reconciliationTestWalletIds.add(wallet.getId());
                jdbcTemplate.update("UPDATE wallets SET balance = 49 WHERE id = ?", wallet.getId());
                reconciliationJob.reconcile();
                Long caseId = reconciliationCaseId(wallet.getId());
                User maker = createAdminUser("reconciliation-mismatch-maker@example.com");
                String makerToken = jwtProvider.createToken(maker.getId(), maker.getEmail(), maker.getTier());

                mvc.perform(post(
                                "/admin/reconciliation/cases/{caseId}/projection-rebuild-requests", caseId)
                                .header("Authorization", "Bearer " + makerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Wallet and journal need source investigation.","evidenceReference":"audit:manual-review"}
                                        """))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code").value("WALLET_JOURNAL_MISMATCH"));

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM journal_reconciliation_cases WHERE id = ?",
                        String.class,
                        caseId)).isEqualTo("OPEN");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM reconciliation_case_actions WHERE case_id = ?",
                        Long.class,
                        caseId)).isZero();
                assertThat(walletRepository.findByUserId(walletUser.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("49");
        }

        @Test
        void checkerCanRejectProjectionRebuildWithAuditedReason() throws Exception {
                User walletUser = createWalletUser("reconciliation-reject@example.com", "50");
                Wallet wallet = walletRepository.findByUserId(walletUser.getId()).orElseThrow();
                reconciliationTestWalletIds.add(wallet.getId());
                jdbcTemplate.update(
                        "UPDATE wallet_balance_projections SET balance = 49 WHERE wallet_id = ?",
                        wallet.getId());
                reconciliationJob.reconcile();
                Long caseId = reconciliationCaseId(wallet.getId());
                User maker = createAdminUser("reconciliation-reject-maker@example.com");
                User checker = createAdminUser("reconciliation-reject-checker@example.com");
                String makerToken = jwtProvider.createToken(maker.getId(), maker.getEmail(), maker.getTier());
                String checkerToken = jwtProvider.createToken(checker.getId(), checker.getEmail(), checker.getTier());

                String actionResponse = mvc.perform(post(
                                "/admin/reconciliation/cases/{caseId}/projection-rebuild-requests", caseId)
                                .header("Authorization", "Bearer " + makerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Projection correction requires independent review.","evidenceReference":"audit:reject-test"}
                                        """))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                long actionId = new ObjectMapper().readTree(actionResponse).path("id").asLong();

                mvc.perform(post("/admin/reconciliation/actions/{actionId}/reject", actionId)
                                .header("Authorization", "Bearer " + checkerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Evidence was insufficient to approve a rebuild."}
                                        """))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("REJECTED"));

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM journal_reconciliation_cases WHERE id = ?",
                        String.class,
                        caseId)).isEqualTo("OPEN");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                        BigDecimal.class,
                        wallet.getId())).isEqualByComparingTo("49");
                assertThat(jdbcTemplate.queryForList("""
                        SELECT event_type FROM reconciliation_case_action_events
                         WHERE action_id = ? ORDER BY id
                        """, String.class, actionId)).containsExactly("REQUESTED", "REJECTED");
        }

        @Test
        void checkerCannotApproveProjectionRebuildAfterBalanceSnapshotChanges() throws Exception {
                User walletUser = createWalletUser("reconciliation-stale@example.com", "50");
                Wallet wallet = walletRepository.findByUserId(walletUser.getId()).orElseThrow();
                reconciliationTestWalletIds.add(wallet.getId());
                jdbcTemplate.update(
                        "UPDATE wallet_balance_projections SET balance = 49 WHERE wallet_id = ?",
                        wallet.getId());
                reconciliationJob.reconcile();
                Long caseId = reconciliationCaseId(wallet.getId());
                User maker = createAdminUser("reconciliation-stale-maker@example.com");
                User checker = createAdminUser("reconciliation-stale-checker@example.com");
                String makerToken = jwtProvider.createToken(maker.getId(), maker.getEmail(), maker.getTier());
                String checkerToken = jwtProvider.createToken(checker.getId(), checker.getEmail(), checker.getTier());

                String actionResponse = mvc.perform(post(
                                "/admin/reconciliation/cases/{caseId}/projection-rebuild-requests", caseId)
                                .header("Authorization", "Bearer " + makerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Projection rebuild requested from verified ledger.","evidenceReference":"audit:stale-case"}
                                        """))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
                long actionId = new ObjectMapper().readTree(actionResponse).path("id").asLong();
                jdbcTemplate.update(
                        "UPDATE wallet_balance_projections SET balance = 48 WHERE wallet_id = ?",
                        wallet.getId());

                mvc.perform(post("/admin/reconciliation/actions/{actionId}/approve", actionId)
                                .header("Authorization", "Bearer " + checkerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"reason":"Cannot approve a stale balance snapshot."}
                                        """))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code").value("RECONCILIATION_SNAPSHOT_CHANGED"));

                assertThat(jdbcTemplate.queryForObject(
                        "SELECT status FROM reconciliation_case_actions WHERE id = ?",
                        String.class,
                        actionId)).isEqualTo("PENDING");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT balance FROM wallet_balance_projections WHERE wallet_id = ?",
                        BigDecimal.class,
                        wallet.getId())).isEqualByComparingTo("48");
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

        @Test
        void transfer_sameRequestReplaysAndChangedPayloadConflicts() {
                User sender = createWalletUser("transfer-idempotency-sender@example.com", "100");
                User receiver = createWalletUser("transfer-idempotency-receiver@example.com", "0");

                Transaction first = transferService.transfer(
                        sender.getId(), receiver.getId(), new BigDecimal("25"), "transfer-idempotency-key");
                Transaction replay = transferService.transfer(
                        sender.getId(), receiver.getId(), new BigDecimal("25.00"), "transfer-idempotency-key");

                assertThat(replay.getId()).isEqualTo(first.getId());
                assertThat(jdbcTemplate.queryForObject("""
                                SELECT COUNT(*)
                                  FROM journal_transactions
                                 WHERE source_type = 'P2P_TRANSFER'
                                   AND source_id = ?
                                """, Long.class, sender.getId() + ":" + first.getId())).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM outbox_events
                                 WHERE event_type = 'TRANSFER_COMPLETED'
                                   AND payload->>'transferId' = ?
                                """, Long.class, first.getId().toString())).isEqualTo(1);
                assertThat(walletRepository.findByUserId(sender.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("75");
                assertThat(walletRepository.findByUserId(receiver.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("25");

                assertThatThrownBy(() -> transferService.transfer(
                                sender.getId(), receiver.getId(), new BigDecimal("26"), "transfer-idempotency-key"))
                        .isInstanceOfSatisfying(ApiException.class, ex -> {
                                assertThat(ex.getStatus().value()).isEqualTo(409);
                                assertThat(ex.getCode()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
                        });
        }

        @Test
        void transfer_idempotencyKeyIsScopedToSender() {
                User firstSender = createWalletUser("transfer-key-scope-first@example.com", "50");
                User secondSender = createWalletUser("transfer-key-scope-second@example.com", "50");
                User receiver = createWalletUser("transfer-key-scope-receiver@example.com", "0");

                Transaction first = transferService.transfer(
                        firstSender.getId(), receiver.getId(), new BigDecimal("10"), "shared-transfer-key");
                Transaction second = transferService.transfer(
                        secondSender.getId(), receiver.getId(), new BigDecimal("10"), "shared-transfer-key");

                assertThat(first.getId()).isNotEqualTo(second.getId());
                assertThat(walletRepository.findByUserId(receiver.getId()).orElseThrow().getBalance())
                        .isEqualByComparingTo("20");
                assertThat(jdbcTemplate.queryForObject("""
                                SELECT COUNT(*)
                                  FROM journal_transactions
                                 WHERE source_type = 'P2P_TRANSFER'
                                   AND source_id IN (?, ?)
                                """, Long.class,
                                firstSender.getId() + ":" + first.getId(),
                                secondSender.getId() + ":" + second.getId()))
                        .isEqualTo(2);
        }

        @Test
        void concurrentDuplicateTransferPostsOnlyOnce() throws Exception {
                User sender = createWalletUser("transfer-concurrent-duplicate-sender@example.com", "100");
                User receiver = createWalletUser("transfer-concurrent-duplicate-receiver@example.com", "0");
                ExecutorService executor = Executors.newFixedThreadPool(2);
                CountDownLatch start = new CountDownLatch(1);

                try {
                        Future<Transaction> first = executor.submit(() -> {
                                if (!start.await(10, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Concurrent transfer start timed out");
                                }
                                return transferService.transfer(
                                        sender.getId(), receiver.getId(), new BigDecimal("25"), "duplicate-race-key");
                        });
                        Future<Transaction> second = executor.submit(() -> {
                                if (!start.await(10, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Concurrent transfer start timed out");
                                }
                                return transferService.transfer(
                                        sender.getId(), receiver.getId(), new BigDecimal("25.00"), "duplicate-race-key");
                        });
                        start.countDown();

                        Transaction firstResult = first.get(30, TimeUnit.SECONDS);
                        Transaction secondResult = second.get(30, TimeUnit.SECONDS);
                        assertThat(secondResult.getId()).isEqualTo(firstResult.getId());
                        assertThat(walletRepository.findByUserId(sender.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("75");
                        assertThat(walletRepository.findByUserId(receiver.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("25");
                        assertThat(jdbcTemplate.queryForObject("""
                                        SELECT COUNT(*)
                                          FROM journal_transactions
                                         WHERE source_type = 'P2P_TRANSFER'
                                           AND source_id = ?
                                        """, Long.class, sender.getId() + ":" + firstResult.getId()))
                                .isEqualTo(1);
                        assertThat(jdbcTemplate.queryForObject("""
                                        SELECT COUNT(*) FROM outbox_events
                                         WHERE event_type = 'TRANSFER_COMPLETED'
                                           AND payload->>'transferId' = ?
                                        """, Long.class, firstResult.getId().toString()))
                                .isEqualTo(1);
                } finally {
                        start.countDown();
                        executor.shutdownNow();
                        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
                }
        }

        @Test
        void concurrentTransfers_cannotOverspendAndNeedNoRedisLock() throws Exception {
                User sender = createWalletUser("transfer-concurrent-sender@example.com", "100");
                User receiver = createWalletUser("transfer-concurrent-receiver@example.com", "0");
                int requestCount = 20;
                ExecutorService executor = Executors.newFixedThreadPool(requestCount);
                CountDownLatch ready = new CountDownLatch(requestCount);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();

                try {
                        for (int i = 0; i < requestCount; i++) {
                                String key = "concurrent-transfer-" + i;
                                results.add(executor.submit(() -> {
                                        ready.countDown();
                                        if (!start.await(10, TimeUnit.SECONDS)) {
                                                throw new IllegalStateException("Concurrent transfer start timed out");
                                        }
                                        try {
                                                transferService.transfer(
                                                        sender.getId(),
                                                        receiver.getId(),
                                                        new BigDecimal("10"),
                                                        key);
                                                return true;
                                        } catch (ApiException ex) {
                                                if (!"INSUFFICIENT_BALANCE".equals(ex.getCode())) {
                                                        throw ex;
                                                }
                                                return false;
                                        }
                                }));
                        }

                        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                        start.countDown();

                        long successfulTransfers = 0;
                        for (Future<Boolean> result : results) {
                                if (result.get(30, TimeUnit.SECONDS)) {
                                        successfulTransfers++;
                                }
                        }

                        assertThat(successfulTransfers).isEqualTo(10);
                        assertThat(walletRepository.findByUserId(sender.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("0");
                        assertThat(walletRepository.findByUserId(receiver.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("100");
                        assertThat(jdbcTemplate.queryForObject("""
                                        SELECT COUNT(*)
                                          FROM journal_transactions
                                         WHERE source_type = 'P2P_TRANSFER'
                                           AND source_id LIKE ?
                                        """, Long.class, sender.getId() + ":%")).isEqualTo(10);
                } finally {
                        start.countDown();
                        executor.shutdownNow();
                        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
                }
        }

        @Test
        void concurrentTransfersInOppositeDirections_useStableWalletLockOrder() throws Exception {
                User firstUser = createWalletUser("transfer-opposite-first@example.com", "100");
                User secondUser = createWalletUser("transfer-opposite-second@example.com", "100");
                ExecutorService executor = Executors.newFixedThreadPool(2);
                CountDownLatch start = new CountDownLatch(1);

                try {
                        Future<Transaction> first = executor.submit(() -> {
                                if (!start.await(10, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Concurrent transfer start timed out");
                                }
                                return transferService.transfer(
                                        firstUser.getId(),
                                        secondUser.getId(),
                                        new BigDecimal("10"),
                                        "opposite-transfer-a");
                        });
                        Future<Transaction> second = executor.submit(() -> {
                                if (!start.await(10, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Concurrent transfer start timed out");
                                }
                                return transferService.transfer(
                                        secondUser.getId(),
                                        firstUser.getId(),
                                        new BigDecimal("10"),
                                        "opposite-transfer-b");
                        });
                        start.countDown();

                        assertThat(first.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo("SUCCESS");
                        assertThat(second.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo("SUCCESS");
                        assertThat(walletRepository.findByUserId(firstUser.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("100");
                        assertThat(walletRepository.findByUserId(secondUser.getId()).orElseThrow().getBalance())
                                .isEqualByComparingTo("100");
                } finally {
                        start.countDown();
                        executor.shutdownNow();
                        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
                }
        }

        private User createWalletUser(String email, String openingBalance) {
                User user = User.createWithEmail(email, "hash");
                userRepository.save(user);
                walletService.createWalletIfAbsent(user.getId());
                if (new BigDecimal(openingBalance).signum() > 0) {
                        walletService.creditWallet(user.getId(), new BigDecimal(openingBalance));
                }
                return user;
        }

        private User createAdminUser(String email) {
                User user = User.createWithEmail(email, "hash");
                userRepository.save(user);
                jdbcTemplate.update("""
                        INSERT INTO user_roles (user_id, role, grant_reason)
                        VALUES (?, 'ADMIN', 'Test-only seeded administrator role')
                        """, user.getId());
                return user;
        }

        private Long reconciliationCaseId(Long walletId) {
                return jdbcTemplate.queryForObject("""
                        SELECT id FROM journal_reconciliation_cases
                         WHERE case_key = ?
                        """, Long.class, "WALLET:" + walletId + ":BALANCE_MISMATCH");
        }
}