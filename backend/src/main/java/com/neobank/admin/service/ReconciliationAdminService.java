package com.neobank.admin.service;

import com.neobank.admin.dto.ReconciliationActionEventResponse;
import com.neobank.admin.dto.ReconciliationActionRequest;
import com.neobank.admin.dto.ReconciliationActionResponse;
import com.neobank.admin.dto.ReconciliationCaseResponse;
import com.neobank.admin.dto.ReconciliationReviewRequest;
import com.neobank.common.exception.ApiException;
import com.neobank.ledger.service.JournalReconciliationService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

@Service
public class ReconciliationAdminService {

    private static final String CASE_SELECT = """
            SELECT id, case_key, case_type, wallet_id, wallet_balance,
                   projection_balance, journal_balance, total_debits, total_credits,
                   unbalanced_transactions, status, occurrence_count,
                   first_detected_at, last_detected_at
              FROM journal_reconciliation_cases
            """;

    private static final String ACTION_SELECT = """
            SELECT id, case_id, action_type, status, maker_user_id, checker_user_id,
                   maker_reason, maker_evidence_reference, checker_reason,
                   wallet_balance_before, projection_balance_before, journal_balance_before,
                   projection_balance_after, created_at, reviewed_at, applied_at
              FROM reconciliation_case_actions
            """;

    private final JdbcTemplate jdbcTemplate;
    private final JournalReconciliationService journalReconciliationService;

    public ReconciliationAdminService(
            JdbcTemplate jdbcTemplate,
            JournalReconciliationService journalReconciliationService) {
        this.jdbcTemplate = jdbcTemplate;
        this.journalReconciliationService = journalReconciliationService;
    }

    @Transactional(readOnly = true)
    public List<ReconciliationCaseResponse> listCases(String status) {
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(
                    CASE_SELECT + " ORDER BY last_detected_at DESC, id DESC",
                    ReconciliationAdminService::mapCase);
        }
        if (!List.of("OPEN", "IN_REVIEW", "RESOLVED").contains(status)) {
            throw ApiException.badRequest("INVALID_RECONCILIATION_STATUS", "Reconciliation status is invalid");
        }
        return jdbcTemplate.query(
                CASE_SELECT + " WHERE status = ? ORDER BY last_detected_at DESC, id DESC",
                ReconciliationAdminService::mapCase,
                status);
    }

    @Transactional(readOnly = true)
    public ReconciliationCaseResponse getCase(long caseId) {
        return jdbcTemplate.query(
                        CASE_SELECT + " WHERE id = ?",
                        ReconciliationAdminService::mapCase,
                        caseId)
                .stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Reconciliation case not found"));
    }

    @Transactional(readOnly = true)
    public List<ReconciliationActionResponse> listActions(long caseId) {
        ensureCaseExists(caseId);
        return jdbcTemplate.query(
                ACTION_SELECT + " WHERE case_id = ? ORDER BY created_at, id",
                ReconciliationAdminService::mapAction,
                caseId);
    }

    @Transactional(readOnly = true)
    public List<ReconciliationActionEventResponse> listActionEvents(long actionId) {
        ensureActionExists(actionId);
        return jdbcTemplate.query("""
                SELECT id, event_type, actor_user_id, reason, evidence_reference,
                       wallet_balance, projection_balance, journal_balance, created_at
                  FROM reconciliation_case_action_events
                 WHERE action_id = ?
                 ORDER BY created_at, id
                """, ReconciliationAdminService::mapActionEvent, actionId);
    }

    @Transactional
    public ReconciliationActionResponse requestProjectionRebuild(
            long caseId,
            long makerUserId,
            ReconciliationActionRequest request) {
        LockedCase reconciliationCase = lockCase(caseId);
        if (!"OPEN".equals(reconciliationCase.status())) {
            throw ApiException.conflict("RECONCILIATION_CASE_NOT_OPEN", "Case is not open for a new action");
        }
        if (!"WALLET_BALANCE_MISMATCH".equals(reconciliationCase.caseType())
                || reconciliationCase.walletId() == null) {
            throw ApiException.conflict(
                    "PROJECTION_REBUILD_NOT_SUPPORTED",
                    "Projection rebuild requests are only supported for wallet mismatch cases");
        }

        Snapshot snapshot = lockAndReadSnapshot(reconciliationCase.walletId());
        ensureProjectionOnlyMismatch(snapshot);

        Long actionId = jdbcTemplate.queryForObject("""
                INSERT INTO reconciliation_case_actions (
                    case_id, action_type, status, maker_user_id,
                    maker_reason, maker_evidence_reference,
                    wallet_balance_before, projection_balance_before, journal_balance_before
                )
                VALUES (?, 'PROJECTION_REBUILD', 'PENDING', ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                Long.class,
                caseId,
                makerUserId,
                request.reason().trim(),
                request.evidenceReference().trim(),
                snapshot.walletBalance(),
                snapshot.projectionBalance(),
                snapshot.journalBalance());

        int updated = jdbcTemplate.update("""
                UPDATE journal_reconciliation_cases
                   SET status = 'IN_REVIEW'
                 WHERE id = ? AND status = 'OPEN'
                """, caseId);
        requireOne(updated, "Reconciliation case changed while submitting the action");

        appendEvent(
                actionId,
                "REQUESTED",
                makerUserId,
                request.reason().trim(),
                request.evidenceReference().trim(),
                snapshot);
        return getAction(actionId);
    }

    @Transactional
    public ReconciliationActionResponse approve(long actionId, long checkerUserId, ReconciliationReviewRequest request) {
        LockedAction action = lockAction(actionId);
        ensurePendingAndSeparate(action, checkerUserId);
        LockedCase reconciliationCase = lockCase(action.caseId());
        if (!"IN_REVIEW".equals(reconciliationCase.status())) {
            throw ApiException.conflict("RECONCILIATION_CASE_NOT_IN_REVIEW", "Case is not awaiting review");
        }

        Snapshot snapshot = lockAndReadSnapshot(reconciliationCase.walletId());
        ensureSnapshotUnchanged(action, snapshot);
        ensureProjectionOnlyMismatch(snapshot);
        ensureJournalIsBalanced();

        jdbcTemplate.update("""
                INSERT INTO wallet_balance_projections (wallet_id, balance)
                VALUES (?, ?)
                ON CONFLICT (wallet_id) DO UPDATE
                   SET balance = EXCLUDED.balance,
                       version = wallet_balance_projections.version + 1,
                       updated_at = now()
                """, reconciliationCase.walletId(), snapshot.journalBalance());

        Snapshot after = snapshot.withProjectionBalance(snapshot.journalBalance());
        int caseUpdated = jdbcTemplate.update("""
                UPDATE journal_reconciliation_cases
                   SET status = 'RESOLVED'
                 WHERE id = ? AND status = 'IN_REVIEW'
                """, action.caseId());
        requireOne(caseUpdated, "Reconciliation case changed while approving the action");

        int actionUpdated = jdbcTemplate.update("""
                UPDATE reconciliation_case_actions
                   SET status = 'APPROVED',
                       checker_user_id = ?,
                       checker_reason = ?,
                       projection_balance_after = ?,
                       reviewed_at = now(),
                       applied_at = now()
                 WHERE id = ? AND status = 'PENDING'
                """, checkerUserId, request.reason().trim(), after.projectionBalance(), actionId);
        requireOne(actionUpdated, "Reconciliation action changed while approving it");
        appendEvent(actionId, "APPROVED", checkerUserId, request.reason().trim(), null, after);
        return getAction(actionId);
    }

    @Transactional
    public ReconciliationActionResponse reject(long actionId, long checkerUserId, ReconciliationReviewRequest request) {
        LockedAction action = lockAction(actionId);
        ensurePendingAndSeparate(action, checkerUserId);
        LockedCase reconciliationCase = lockCase(action.caseId());
        if (!"IN_REVIEW".equals(reconciliationCase.status())) {
            throw ApiException.conflict("RECONCILIATION_CASE_NOT_IN_REVIEW", "Case is not awaiting review");
        }

        Snapshot snapshot = lockAndReadSnapshot(reconciliationCase.walletId());
        int caseUpdated = jdbcTemplate.update("""
                UPDATE journal_reconciliation_cases
                   SET status = 'OPEN'
                 WHERE id = ? AND status = 'IN_REVIEW'
                """, action.caseId());
        requireOne(caseUpdated, "Reconciliation case changed while rejecting the action");

        int actionUpdated = jdbcTemplate.update("""
                UPDATE reconciliation_case_actions
                   SET status = 'REJECTED',
                       checker_user_id = ?,
                       checker_reason = ?,
                       reviewed_at = now()
                 WHERE id = ? AND status = 'PENDING'
                """, checkerUserId, request.reason().trim(), actionId);
        requireOne(actionUpdated, "Reconciliation action changed while rejecting it");
        appendEvent(actionId, "REJECTED", checkerUserId, request.reason().trim(), null, snapshot);
        return getAction(actionId);
    }

    private Snapshot lockAndReadSnapshot(long walletId) {
        jdbcTemplate.queryForObject(
                "SELECT id FROM wallets WHERE id = ? FOR UPDATE",
                Long.class,
                walletId);
        Snapshot snapshot = jdbcTemplate.query("""
                SELECT w.balance AS wallet_balance,
                       p.balance AS projection_balance,
                       COALESCE(SUM(
                           CASE WHEN coa.account_code = 'WALLET_LIABILITY'
                                THEN jl.credit_amount - jl.debit_amount
                                ELSE 0
                           END
                       ), 0) AS journal_balance
                  FROM wallets w
                  LEFT JOIN wallet_balance_projections p ON p.wallet_id = w.id
                  LEFT JOIN journal_lines jl ON jl.wallet_id = w.id
                  LEFT JOIN chart_of_accounts coa
                    ON coa.id = jl.account_id AND coa.account_code = 'WALLET_LIABILITY'
                 WHERE w.id = ?
                 GROUP BY w.id, w.balance, p.balance
                """,
                rs -> rs.next()
                        ? new Snapshot(
                                rs.getBigDecimal("wallet_balance"),
                                rs.getBigDecimal("projection_balance"),
                                rs.getBigDecimal("journal_balance"))
                        : null,
                walletId);
        if (snapshot == null) {
            throw ApiException.notFound("Wallet not found");
        }
        return snapshot;
    }

    private void ensureProjectionOnlyMismatch(Snapshot snapshot) {
        if (!sameAmount(snapshot.walletBalance(), snapshot.journalBalance())) {
            throw ApiException.conflict(
                    "WALLET_JOURNAL_MISMATCH",
                    "Wallet and journal disagree; automated projection rebuild is not permitted");
        }
        if (sameAmount(snapshot.projectionBalance(), snapshot.journalBalance())) {
            throw ApiException.conflict(
                    "PROJECTION_ALREADY_MATCHES",
                    "Projection already matches the journal-derived balance");
        }
    }

    private void ensureSnapshotUnchanged(LockedAction action, Snapshot current) {
        if (!sameAmount(action.walletBalanceBefore(), current.walletBalance())
                || !sameAmount(action.projectionBalanceBefore(), current.projectionBalance())
                || !sameAmount(action.journalBalanceBefore(), current.journalBalance())) {
            throw ApiException.conflict(
                    "RECONCILIATION_SNAPSHOT_CHANGED",
                    "Balances changed after the maker submitted this action; investigate and submit a new request");
        }
    }

    private void ensureJournalIsBalanced() {
        JournalReconciliationService.JournalAudit audit = journalReconciliationService.inspect();
        if (!audit.trialBalanceBalanced() || audit.unbalancedTransactions() != 0) {
            throw ApiException.conflict(
                    "JOURNAL_NOT_BALANCED",
                    "Projection rebuild is blocked while journal integrity findings exist");
        }
    }

    private LockedCase lockCase(long caseId) {
        LockedCase reconciliationCase = jdbcTemplate.query("""
                SELECT id, case_type, wallet_id, status
                  FROM journal_reconciliation_cases
                 WHERE id = ?
                 FOR UPDATE
                """,
                rs -> rs.next()
                        ? new LockedCase(
                                rs.getLong("id"),
                                rs.getString("case_type"),
                                (Long) rs.getObject("wallet_id"),
                                rs.getString("status"))
                        : null,
                caseId);
        if (reconciliationCase == null) {
            throw ApiException.notFound("Reconciliation case not found");
        }
        return reconciliationCase;
    }

    private LockedAction lockAction(long actionId) {
        LockedAction action = jdbcTemplate.query("""
                SELECT id, case_id, status, maker_user_id,
                       wallet_balance_before, projection_balance_before, journal_balance_before
                  FROM reconciliation_case_actions
                 WHERE id = ?
                 FOR UPDATE
                """,
                rs -> rs.next()
                        ? new LockedAction(
                                rs.getLong("id"),
                                rs.getLong("case_id"),
                                rs.getString("status"),
                                rs.getLong("maker_user_id"),
                                rs.getBigDecimal("wallet_balance_before"),
                                rs.getBigDecimal("projection_balance_before"),
                                rs.getBigDecimal("journal_balance_before"))
                        : null,
                actionId);
        if (action == null) {
            throw ApiException.notFound("Reconciliation action not found");
        }
        return action;
    }

    private void ensurePendingAndSeparate(LockedAction action, long checkerUserId) {
        if (!"PENDING".equals(action.status())) {
            throw ApiException.conflict("RECONCILIATION_ACTION_NOT_PENDING", "Action has already been reviewed");
        }
        if (action.makerUserId() == checkerUserId) {
            throw ApiException.forbidden("Maker cannot review their own reconciliation action");
        }
    }

    private ReconciliationActionResponse getAction(long actionId) {
        return jdbcTemplate.query(
                        ACTION_SELECT + " WHERE id = ?",
                        ReconciliationAdminService::mapAction,
                        actionId)
                .stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("Reconciliation action not found"));
    }

    private void ensureCaseExists(long caseId) {
        if (jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal_reconciliation_cases WHERE id = ?",
                Integer.class,
                caseId) == 0) {
            throw ApiException.notFound("Reconciliation case not found");
        }
    }

    private void ensureActionExists(long actionId) {
        if (jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reconciliation_case_actions WHERE id = ?",
                Integer.class,
                actionId) == 0) {
            throw ApiException.notFound("Reconciliation action not found");
        }
    }

    private void appendEvent(
            long actionId,
            String eventType,
            long actorUserId,
            String reason,
            String evidenceReference,
            Snapshot snapshot) {
        jdbcTemplate.update("""
                INSERT INTO reconciliation_case_action_events (
                    action_id, event_type, actor_user_id, reason, evidence_reference,
                    wallet_balance, projection_balance, journal_balance
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                actionId,
                eventType,
                actorUserId,
                reason,
                evidenceReference,
                snapshot.walletBalance(),
                snapshot.projectionBalance(),
                snapshot.journalBalance());
    }

    private static boolean sameAmount(BigDecimal first, BigDecimal second) {
        return first == null ? second == null : second != null && first.compareTo(second) == 0;
    }

    private static void requireOne(int updated, String message) {
        if (updated != 1) {
            throw ApiException.conflict("RECONCILIATION_STATE_CHANGED", message);
        }
    }

    private static ReconciliationCaseResponse mapCase(ResultSet rs, int rowNum) throws SQLException {
        return new ReconciliationCaseResponse(
                rs.getLong("id"),
                rs.getString("case_key"),
                rs.getString("case_type"),
                (Long) rs.getObject("wallet_id"),
                rs.getBigDecimal("wallet_balance"),
                rs.getBigDecimal("projection_balance"),
                rs.getBigDecimal("journal_balance"),
                rs.getBigDecimal("total_debits"),
                rs.getBigDecimal("total_credits"),
                (Long) rs.getObject("unbalanced_transactions"),
                rs.getString("status"),
                rs.getLong("occurrence_count"),
                rs.getTimestamp("first_detected_at").toInstant(),
                rs.getTimestamp("last_detected_at").toInstant());
    }

    private static ReconciliationActionResponse mapAction(ResultSet rs, int rowNum) throws SQLException {
        return new ReconciliationActionResponse(
                rs.getLong("id"),
                rs.getLong("case_id"),
                rs.getString("action_type"),
                rs.getString("status"),
                rs.getLong("maker_user_id"),
                (Long) rs.getObject("checker_user_id"),
                rs.getString("maker_reason"),
                rs.getString("maker_evidence_reference"),
                rs.getString("checker_reason"),
                rs.getBigDecimal("wallet_balance_before"),
                rs.getBigDecimal("projection_balance_before"),
                rs.getBigDecimal("journal_balance_before"),
                rs.getBigDecimal("projection_balance_after"),
                rs.getTimestamp("created_at").toInstant(),
                timestampToInstant(rs.getTimestamp("reviewed_at")),
                timestampToInstant(rs.getTimestamp("applied_at")));
    }

    private static ReconciliationActionEventResponse mapActionEvent(ResultSet rs, int rowNum) throws SQLException {
        return new ReconciliationActionEventResponse(
                rs.getLong("id"),
                rs.getString("event_type"),
                rs.getLong("actor_user_id"),
                rs.getString("reason"),
                rs.getString("evidence_reference"),
                rs.getBigDecimal("wallet_balance"),
                rs.getBigDecimal("projection_balance"),
                rs.getBigDecimal("journal_balance"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static java.time.Instant timestampToInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private record LockedCase(long id, String caseType, Long walletId, String status) {
    }

    private record LockedAction(
            long id,
            long caseId,
            String status,
            long makerUserId,
            BigDecimal walletBalanceBefore,
            BigDecimal projectionBalanceBefore,
            BigDecimal journalBalanceBefore) {
    }

    private record Snapshot(
            BigDecimal walletBalance,
            BigDecimal projectionBalance,
            BigDecimal journalBalance) {

        private Snapshot withProjectionBalance(BigDecimal value) {
            return new Snapshot(walletBalance, value, journalBalance);
        }
    }
}
