ALTER TABLE journal_reconciliation_cases
    DROP CONSTRAINT journal_reconciliation_cases_status_check;

ALTER TABLE journal_reconciliation_cases
    ADD CONSTRAINT ck_journal_reconciliation_case_status
        CHECK (status IN ('OPEN', 'IN_REVIEW', 'RESOLVED'));

CREATE TABLE reconciliation_case_actions (
    id                          BIGSERIAL PRIMARY KEY,
    case_id                     BIGINT NOT NULL REFERENCES journal_reconciliation_cases(id),
    action_type                 TEXT NOT NULL CHECK (action_type = 'PROJECTION_REBUILD'),
    status                      TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    maker_user_id               BIGINT NOT NULL REFERENCES users(id),
    checker_user_id             BIGINT REFERENCES users(id),
    maker_reason                TEXT NOT NULL CHECK (length(trim(maker_reason)) >= 10),
    maker_evidence_reference    TEXT NOT NULL CHECK (length(trim(maker_evidence_reference)) > 0),
    checker_reason              TEXT,
    wallet_balance_before       NUMERIC(18,2) NOT NULL,
    projection_balance_before  NUMERIC(18,2),
    journal_balance_before      NUMERIC(18,2) NOT NULL,
    projection_balance_after    NUMERIC(18,2),
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now(),
    reviewed_at                 TIMESTAMPTZ,
    applied_at                  TIMESTAMPTZ,
    CONSTRAINT ck_reconciliation_action_checker CHECK (
        (status = 'PENDING' AND checker_user_id IS NULL AND reviewed_at IS NULL)
        OR (status IN ('APPROVED', 'REJECTED') AND checker_user_id IS NOT NULL AND reviewed_at IS NOT NULL)
    ),
    CONSTRAINT ck_reconciliation_action_separation CHECK (
        checker_user_id IS NULL OR checker_user_id <> maker_user_id
    ),
    CONSTRAINT ck_reconciliation_action_applied CHECK (
        (status = 'APPROVED' AND applied_at IS NOT NULL AND projection_balance_after IS NOT NULL)
        OR (status <> 'APPROVED' AND applied_at IS NULL AND projection_balance_after IS NULL)
    )
);

CREATE UNIQUE INDEX uq_reconciliation_pending_action_per_case
    ON reconciliation_case_actions(case_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_reconciliation_case_actions_case
    ON reconciliation_case_actions(case_id, created_at, id);

CREATE TABLE reconciliation_case_action_events (
    id              BIGSERIAL PRIMARY KEY,
    action_id       BIGINT NOT NULL REFERENCES reconciliation_case_actions(id),
    event_type      TEXT NOT NULL CHECK (event_type IN ('REQUESTED', 'APPROVED', 'REJECTED')),
    actor_user_id   BIGINT NOT NULL REFERENCES users(id),
    reason          TEXT NOT NULL CHECK (length(trim(reason)) >= 10),
    evidence_reference TEXT,
    wallet_balance  NUMERIC(18,2) NOT NULL,
    projection_balance NUMERIC(18,2),
    journal_balance NUMERIC(18,2) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_reconciliation_case_action_events_action
    ON reconciliation_case_action_events(action_id, created_at, id);

CREATE FUNCTION prevent_reconciliation_action_event_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'reconciliation action events are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER reconciliation_action_events_are_immutable
BEFORE UPDATE OR DELETE ON reconciliation_case_action_events
FOR EACH ROW EXECUTE FUNCTION prevent_reconciliation_action_event_mutation();
