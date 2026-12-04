CREATE TABLE topup_capture_repair_requests (
    id                              BIGSERIAL PRIMARY KEY,
    payment_intent_id               UUID NOT NULL REFERENCES payment_intents(id),
    provider_payment_id             TEXT NOT NULL,
    provider_order_id               TEXT NOT NULL,
    expected_amount_paise           BIGINT NOT NULL CHECK (expected_amount_paise >= 100),
    expected_currency               CHAR(3) NOT NULL CHECK (expected_currency = 'INR'),
    status                          TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    maker_user_id                   BIGINT NOT NULL REFERENCES users(id),
    maker_reason                    TEXT NOT NULL CHECK (length(trim(maker_reason)) >= 10),
    maker_evidence_reference        TEXT NOT NULL CHECK (length(trim(maker_evidence_reference)) >= 3),
    checker_user_id                 BIGINT REFERENCES users(id),
    checker_reason                  TEXT,
    resulting_journal_transaction_id BIGINT REFERENCES journal_transactions(id),
    created_at                      TIMESTAMPTZ NOT NULL DEFAULT now(),
    reviewed_at                     TIMESTAMPTZ,
    applied_at                      TIMESTAMPTZ,
    CONSTRAINT ck_topup_capture_repair_decision CHECK (
        (status = 'PENDING'
            AND checker_user_id IS NULL
            AND checker_reason IS NULL
            AND resulting_journal_transaction_id IS NULL
            AND reviewed_at IS NULL
            AND applied_at IS NULL)
        OR (status = 'APPROVED'
            AND checker_user_id IS NOT NULL
            AND checker_reason IS NOT NULL
            AND length(trim(checker_reason)) >= 10
            AND resulting_journal_transaction_id IS NOT NULL
            AND reviewed_at IS NOT NULL
            AND applied_at IS NOT NULL)
        OR (status = 'REJECTED'
            AND checker_user_id IS NOT NULL
            AND checker_reason IS NOT NULL
            AND length(trim(checker_reason)) >= 10
            AND resulting_journal_transaction_id IS NULL
            AND reviewed_at IS NOT NULL
            AND applied_at IS NULL)
    ),
    CONSTRAINT ck_topup_capture_repair_separation CHECK (
        checker_user_id IS NULL OR checker_user_id <> maker_user_id
    )
);

CREATE UNIQUE INDEX uq_topup_capture_repair_pending_intent
    ON topup_capture_repair_requests(payment_intent_id)
    WHERE status = 'PENDING';

CREATE UNIQUE INDEX uq_topup_capture_repair_pending_payment
    ON topup_capture_repair_requests(provider_payment_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_topup_capture_repair_status
    ON topup_capture_repair_requests(status, id DESC);

CREATE TABLE topup_capture_repair_events (
    id                  BIGSERIAL PRIMARY KEY,
    request_id          BIGINT NOT NULL REFERENCES topup_capture_repair_requests(id),
    actor_user_id       BIGINT NOT NULL REFERENCES users(id),
    action              TEXT NOT NULL CHECK (action IN ('REQUESTED', 'APPROVED', 'REJECTED')),
    reason              TEXT NOT NULL CHECK (length(trim(reason)) >= 10),
    evidence_reference  TEXT NOT NULL CHECK (length(trim(evidence_reference)) >= 3),
    resulting_journal_transaction_id BIGINT REFERENCES journal_transactions(id),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_topup_capture_repair_event_journal CHECK (
        (action = 'APPROVED' AND resulting_journal_transaction_id IS NOT NULL)
        OR (action IN ('REQUESTED', 'REJECTED') AND resulting_journal_transaction_id IS NULL)
    )
);

CREATE INDEX idx_topup_capture_repair_events_request
    ON topup_capture_repair_events(request_id, id);

CREATE FUNCTION prevent_topup_capture_repair_event_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'top-up capture repair events are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER topup_capture_repair_events_are_immutable
BEFORE UPDATE OR DELETE ON topup_capture_repair_events
FOR EACH ROW EXECUTE FUNCTION prevent_topup_capture_repair_event_mutation();
