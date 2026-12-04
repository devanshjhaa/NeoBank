CREATE TABLE journal_reconciliation_cases (
    id                      BIGSERIAL PRIMARY KEY,
    case_key                TEXT NOT NULL UNIQUE,
    case_type               TEXT NOT NULL CHECK (
        case_type IN (
            'TRIAL_BALANCE_MISMATCH',
            'UNBALANCED_JOURNAL_TRANSACTIONS',
            'WALLET_BALANCE_MISMATCH'
        )
    ),
    wallet_id               BIGINT REFERENCES wallets(id),
    wallet_balance          NUMERIC,
    projection_balance      NUMERIC,
    journal_balance         NUMERIC,
    total_debits            NUMERIC,
    total_credits           NUMERIC,
    unbalanced_transactions BIGINT,
    status                  TEXT NOT NULL DEFAULT 'OPEN'
                            CHECK (status = 'OPEN'),
    occurrence_count        BIGINT NOT NULL DEFAULT 1 CHECK (occurrence_count > 0),
    first_detected_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_detected_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_journal_reconciliation_case_wallet CHECK (
        (case_type = 'WALLET_BALANCE_MISMATCH' AND wallet_id IS NOT NULL)
        OR (case_type <> 'WALLET_BALANCE_MISMATCH' AND wallet_id IS NULL)
    )
);

CREATE INDEX idx_journal_reconciliation_cases_open
    ON journal_reconciliation_cases(last_detected_at DESC)
    WHERE status = 'OPEN';
