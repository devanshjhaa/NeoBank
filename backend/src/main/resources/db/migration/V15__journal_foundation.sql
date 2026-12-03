ALTER TABLE payouts DROP CONSTRAINT IF EXISTS payouts_status_check;

ALTER TABLE payouts
    ADD CONSTRAINT payouts_status_check
        CHECK (status IN ('INIT', 'PROCESSING', 'SUCCESS', 'FAILED', 'UNKNOWN'));

UPDATE payouts
SET status = 'UNKNOWN',
    updated_at = now()
WHERE status = 'PROCESSING';

CREATE TABLE chart_of_accounts (
    id              BIGSERIAL PRIMARY KEY,
    account_code    TEXT NOT NULL UNIQUE,
    account_name    TEXT NOT NULL,
    account_type    TEXT NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    normal_side     TEXT NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE journal_transactions (
    id              BIGSERIAL PRIMARY KEY,
    source_type     TEXT NOT NULL,
    source_id       TEXT NOT NULL,
    description     TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_journal_source UNIQUE (source_type, source_id)
);

CREATE TABLE journal_lines (
    id                      BIGSERIAL PRIMARY KEY,
    journal_transaction_id  BIGINT NOT NULL REFERENCES journal_transactions(id),
    account_id              BIGINT NOT NULL REFERENCES chart_of_accounts(id),
    wallet_id               BIGINT REFERENCES wallets(id),
    debit_amount            NUMERIC(18,2) NOT NULL DEFAULT 0 CHECK (debit_amount >= 0),
    credit_amount           NUMERIC(18,2) NOT NULL DEFAULT 0 CHECK (credit_amount >= 0),
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_journal_line_one_sided CHECK (
        (debit_amount > 0 AND credit_amount = 0)
        OR (credit_amount > 0 AND debit_amount = 0)
    )
);

CREATE INDEX idx_journal_lines_transaction ON journal_lines(journal_transaction_id);
CREATE INDEX idx_journal_lines_wallet ON journal_lines(wallet_id);

CREATE TABLE wallet_balance_projections (
    wallet_id       BIGINT PRIMARY KEY REFERENCES wallets(id),
    balance         NUMERIC(18,2) NOT NULL CHECK (balance >= 0),
    version         BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE legacy_wallet_balance_reconciliations (
    wallet_id           BIGINT PRIMARY KEY REFERENCES wallets(id),
    balance_at_cutover  NUMERIC(18,2) NOT NULL CHECK (balance_at_cutover > 0),
    status              TEXT NOT NULL DEFAULT 'REVIEW_REQUIRED'
                        CHECK (status IN ('REVIEW_REQUIRED', 'RECONCILED', 'ADJUSTED')),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at         TIMESTAMPTZ,
    resolution_reference TEXT
);

INSERT INTO chart_of_accounts (account_code, account_name, account_type, normal_side)
VALUES
    ('WALLET_LIABILITY', 'Synthetic user wallet liabilities', 'LIABILITY', 'CREDIT'),
    ('DEMO_BALANCE_ADJUSTMENT', 'Synthetic demo balance adjustments', 'EQUITY', 'CREDIT'),
    ('LEGACY_MIGRATION_SUSPENSE', 'Unreconciled legacy wallet balances; not cash', 'ASSET', 'DEBIT');

CREATE FUNCTION assert_journal_transaction_balanced() RETURNS TRIGGER AS $$
DECLARE
    target_transaction_id BIGINT;
    total_debits NUMERIC(18,2);
    total_credits NUMERIC(18,2);
BEGIN
    IF TG_TABLE_NAME = 'journal_transactions' THEN
        target_transaction_id := NEW.id;
    ELSIF TG_OP = 'DELETE' THEN
        target_transaction_id := OLD.journal_transaction_id;
    ELSE
        target_transaction_id := NEW.journal_transaction_id;
    END IF;

    SELECT COALESCE(SUM(debit_amount), 0), COALESCE(SUM(credit_amount), 0)
      INTO total_debits, total_credits
      FROM journal_lines
     WHERE journal_transaction_id = target_transaction_id;

    IF total_debits <= 0 OR total_debits <> total_credits THEN
        RAISE EXCEPTION 'unbalanced journal transaction %: debits %, credits %',
            target_transaction_id, total_debits, total_credits;
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER journal_transaction_must_balance
AFTER INSERT OR UPDATE ON journal_transactions
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION assert_journal_transaction_balanced();

CREATE CONSTRAINT TRIGGER journal_lines_must_balance
AFTER INSERT OR UPDATE OR DELETE ON journal_lines
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION assert_journal_transaction_balanced();

CREATE FUNCTION prevent_journal_line_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'journal lines are immutable; post a reversing transaction';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER journal_lines_are_immutable
BEFORE UPDATE OR DELETE ON journal_lines
FOR EACH ROW EXECUTE FUNCTION prevent_journal_line_mutation();

INSERT INTO wallet_balance_projections (wallet_id, balance)
SELECT id, balance FROM wallets;

INSERT INTO legacy_wallet_balance_reconciliations (wallet_id, balance_at_cutover)
SELECT id, balance FROM wallets WHERE balance > 0;

UPDATE wallets
SET status = 'FROZEN',
    updated_at = now()
WHERE balance > 0;

INSERT INTO journal_transactions (source_type, source_id, description)
SELECT 'LEGACY_OPENING_BALANCE', id::TEXT,
       'Unreconciled legacy wallet balance moved to migration suspense at V15 cutover'
FROM wallets
WHERE balance > 0;

INSERT INTO journal_lines (
    journal_transaction_id, account_id, wallet_id, debit_amount, credit_amount
)
SELECT jt.id, coa.id, w.id, w.balance, 0
FROM wallets w
JOIN journal_transactions jt
  ON jt.source_type = 'LEGACY_OPENING_BALANCE' AND jt.source_id = w.id::TEXT
JOIN chart_of_accounts coa ON coa.account_code = 'LEGACY_MIGRATION_SUSPENSE'
WHERE w.balance > 0;

INSERT INTO journal_lines (
    journal_transaction_id, account_id, wallet_id, debit_amount, credit_amount
)
SELECT jt.id, coa.id, w.id, 0, w.balance
FROM wallets w
JOIN journal_transactions jt
  ON jt.source_type = 'LEGACY_OPENING_BALANCE' AND jt.source_id = w.id::TEXT
JOIN chart_of_accounts coa ON coa.account_code = 'WALLET_LIABILITY'
WHERE w.balance > 0;
