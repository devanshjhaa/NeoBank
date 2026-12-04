package com.neobank.jobs.reconciliation;

import com.neobank.ledger.service.JournalReconciliationService;
import com.neobank.ledger.service.JournalReconciliationCaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ReconciliationJob {

    private static final Logger log =
            LoggerFactory.getLogger(ReconciliationJob.class);

    private final JournalReconciliationService journalReconciliationService;
    private final JournalReconciliationCaseService journalReconciliationCaseService;

    public ReconciliationJob(
            JournalReconciliationService journalReconciliationService,
            JournalReconciliationCaseService journalReconciliationCaseService) {
        this.journalReconciliationService = journalReconciliationService;
        this.journalReconciliationCaseService = journalReconciliationCaseService;
    }

    @Scheduled(cron = "0 0 * * * *")
    public void reconcile() {
        JournalReconciliationService.JournalAudit audit = journalReconciliationService.inspect();

        if (!audit.trialBalanceBalanced()) {
            log.error("JOURNAL_TRIAL_BALANCE_MISMATCH debits={} credits={}",
                    audit.totalDebits(), audit.totalCredits());
        }
        if (audit.unbalancedTransactions() > 0) {
            log.error("UNBALANCED_JOURNAL_TRANSACTIONS count={}", audit.unbalancedTransactions());
        }
        for (JournalReconciliationService.WalletMismatch mismatch : audit.walletMismatches()) {
            log.error(
                    "JOURNAL_WALLET_BALANCE_MISMATCH walletId={} walletBalance={} projectionBalance={} journalBalance={}",
                    mismatch.walletId(),
                    mismatch.walletBalance(),
                    mismatch.projectionBalance(),
                    mismatch.journalBalance());
        }
        journalReconciliationCaseService.recordFindings(audit);
    }
}
