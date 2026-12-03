package com.neobank.ledger.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
public class JournalReconciliationService {

    private final JdbcTemplate jdbcTemplate;

    public JournalReconciliationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JournalAudit inspect() {
        BigDecimal totalDebits = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(debit_amount), 0) FROM journal_lines",
                BigDecimal.class);
        BigDecimal totalCredits = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(credit_amount), 0) FROM journal_lines",
                BigDecimal.class);
        Long unbalancedTransactions = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM (
                      SELECT jt.id
                        FROM journal_transactions jt
                        LEFT JOIN journal_lines jl ON jl.journal_transaction_id = jt.id
                       GROUP BY jt.id
                      HAVING COALESCE(SUM(jl.debit_amount), 0) <= 0
                          OR COALESCE(SUM(jl.debit_amount), 0) <> COALESCE(SUM(jl.credit_amount), 0)
                  ) unbalanced
                """, Long.class);

        List<WalletMismatch> walletMismatches = jdbcTemplate.query("""
                WITH journal_wallet_balances AS (
                    SELECT jl.wallet_id,
                           SUM(jl.credit_amount - jl.debit_amount) AS balance
                      FROM journal_lines jl
                      JOIN chart_of_accounts coa ON coa.id = jl.account_id
                     WHERE coa.account_code = 'WALLET_LIABILITY'
                       AND jl.wallet_id IS NOT NULL
                     GROUP BY jl.wallet_id
                )
                SELECT w.id AS wallet_id,
                       w.balance AS wallet_balance,
                       p.balance AS projection_balance,
                       COALESCE(jwb.balance, 0) AS journal_balance
                  FROM wallets w
                  LEFT JOIN wallet_balance_projections p ON p.wallet_id = w.id
                  LEFT JOIN journal_wallet_balances jwb ON jwb.wallet_id = w.id
                 WHERE p.wallet_id IS NULL
                    OR w.balance IS DISTINCT FROM COALESCE(jwb.balance, 0)
                    OR p.balance IS DISTINCT FROM COALESCE(jwb.balance, 0)
                 ORDER BY w.id
                """, (rs, rowNum) -> new WalletMismatch(
                rs.getLong("wallet_id"),
                rs.getBigDecimal("wallet_balance"),
                rs.getBigDecimal("projection_balance"),
                rs.getBigDecimal("journal_balance")));

        return new JournalAudit(
                totalDebits,
                totalCredits,
                unbalancedTransactions,
                walletMismatches);
    }

    public record JournalAudit(
            BigDecimal totalDebits,
            BigDecimal totalCredits,
            long unbalancedTransactions,
            List<WalletMismatch> walletMismatches) {

        public boolean trialBalanceBalanced() {
            return totalDebits.compareTo(totalCredits) == 0;
        }
    }

    public record WalletMismatch(
            long walletId,
            BigDecimal walletBalance,
            BigDecimal projectionBalance,
            BigDecimal journalBalance) {
    }
}
