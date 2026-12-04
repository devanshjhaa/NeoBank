package com.neobank.ledger.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

@Service
public class JournalService {

    private final JdbcTemplate jdbcTemplate;

    public JournalService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void recordWalletAdjustment(Long walletId, BigDecimal amount, boolean credit, String sourceId) {
        Long transactionId = createTransaction(
                "DEMO_BALANCE_ADJUSTMENT",
                sourceId,
                "Synthetic wallet balance adjustment");

        if (credit) {
            addLine(transactionId, "DEMO_BALANCE_ADJUSTMENT", walletId, amount, BigDecimal.ZERO);
            addLine(transactionId, "WALLET_LIABILITY", walletId, BigDecimal.ZERO, amount);
        } else {
            addLine(transactionId, "WALLET_LIABILITY", walletId, amount, BigDecimal.ZERO);
            addLine(transactionId, "DEMO_BALANCE_ADJUSTMENT", walletId, BigDecimal.ZERO, amount);
        }
    }

    public void recordTransfer(Long senderWalletId, Long receiverWalletId, BigDecimal amount, String sourceId) {
        Long transactionId = createTransaction(
                "P2P_TRANSFER",
                sourceId,
                "Synthetic wallet-to-wallet transfer");
        addLine(transactionId, "WALLET_LIABILITY", senderWalletId, amount, BigDecimal.ZERO);
        addLine(transactionId, "WALLET_LIABILITY", receiverWalletId, BigDecimal.ZERO, amount);
    }

    public void recordCapturedTopup(Long walletId, BigDecimal amount, String providerPaymentId) {
        Long transactionId = createTransaction(
                "RAZORPAY_CAPTURE",
                providerPaymentId,
                "Razorpay payment captured and credited to wallet");
        addLine(transactionId, "PROCESSOR_CLEARING_RECEIVABLE", null, amount, BigDecimal.ZERO);
        addLine(transactionId, "WALLET_LIABILITY", walletId, BigDecimal.ZERO, amount);
    }

    public void updateWalletProjection(Long walletId, BigDecimal balance) {
        jdbcTemplate.update("""
                INSERT INTO wallet_balance_projections (wallet_id, balance)
                VALUES (?, ?)
                ON CONFLICT (wallet_id) DO UPDATE
                   SET balance = EXCLUDED.balance,
                       version = wallet_balance_projections.version + 1,
                       updated_at = now()
                """, walletId, balance);
    }

    private Long createTransaction(String sourceType, String sourceId, String description) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO journal_transactions (source_type, source_id, description)
                VALUES (?, ?, ?)
                RETURNING id
                """, Long.class, sourceType, sourceId, description);
    }

    private void addLine(
            Long transactionId,
            String accountCode,
            Long walletId,
            BigDecimal debit,
            BigDecimal credit) {
        jdbcTemplate.update("""
                INSERT INTO journal_lines (
                    journal_transaction_id, account_id, wallet_id, debit_amount, credit_amount
                )
                SELECT ?, id, ?, ?, ?
                  FROM chart_of_accounts
                 WHERE account_code = ?
                """, transactionId, walletId, debit, credit, accountCode);
    }
}
