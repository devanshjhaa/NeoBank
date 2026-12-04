package com.neobank.ledger.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Service
public class JournalReconciliationCaseService {

    private final JdbcTemplate jdbcTemplate;

    public JournalReconciliationCaseService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public void recordFindings(JournalReconciliationService.JournalAudit audit) {
        List<Finding> findings = new ArrayList<>();
        if (!audit.trialBalanceBalanced()) {
            findings.add(new Finding(
                    "GLOBAL:TRIAL_BALANCE",
                    "TRIAL_BALANCE_MISMATCH",
                    null,
                    null,
                    null,
                    null,
                    audit.totalDebits(),
                    audit.totalCredits(),
                    null));
        }
        if (audit.unbalancedTransactions() > 0) {
            findings.add(new Finding(
                    "GLOBAL:UNBALANCED_JOURNALS",
                    "UNBALANCED_JOURNAL_TRANSACTIONS",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    audit.unbalancedTransactions()));
        }
        for (JournalReconciliationService.WalletMismatch mismatch : audit.walletMismatches()) {
            findings.add(new Finding(
                    "WALLET:" + mismatch.walletId() + ":BALANCE_MISMATCH",
                    "WALLET_BALANCE_MISMATCH",
                    mismatch.walletId(),
                    mismatch.walletBalance(),
                    mismatch.projectionBalance(),
                    mismatch.journalBalance(),
                    null,
                    null,
                    null));
        }

        for (Finding finding : findings) {
            persist(finding);
        }
    }

    private void persist(Finding finding) {
        jdbcTemplate.update("""
                INSERT INTO journal_reconciliation_cases (
                    case_key, case_type, wallet_id, wallet_balance,
                    projection_balance, journal_balance, total_debits,
                    total_credits, unbalanced_transactions
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (case_key) DO UPDATE
                   SET wallet_balance = EXCLUDED.wallet_balance,
                       projection_balance = EXCLUDED.projection_balance,
                       journal_balance = EXCLUDED.journal_balance,
                       total_debits = EXCLUDED.total_debits,
                       total_credits = EXCLUDED.total_credits,
                       unbalanced_transactions = EXCLUDED.unbalanced_transactions,
                       status = CASE
                           WHEN journal_reconciliation_cases.status = 'IN_REVIEW' THEN 'IN_REVIEW'
                           ELSE 'OPEN'
                       END,
                       occurrence_count = journal_reconciliation_cases.occurrence_count + 1,
                       last_detected_at = now()
                """,
                finding.caseKey(),
                finding.caseType(),
                finding.walletId(),
                finding.walletBalance(),
                finding.projectionBalance(),
                finding.journalBalance(),
                finding.totalDebits(),
                finding.totalCredits(),
                finding.unbalancedTransactions());
    }

    private record Finding(
            String caseKey,
            String caseType,
            Long walletId,
            BigDecimal walletBalance,
            BigDecimal projectionBalance,
            BigDecimal journalBalance,
            BigDecimal totalDebits,
            BigDecimal totalCredits,
            Long unbalancedTransactions) {
    }
}
