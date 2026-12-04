ALTER TABLE provider_webhook_inbox
    DROP CONSTRAINT provider_webhook_inbox_status_check;

ALTER TABLE provider_webhook_inbox
    ADD CONSTRAINT ck_provider_webhook_inbox_status
        CHECK (status IN (
            'RECEIVED',
            'PROCESSING',
            'RETRY',
            'PROCESSED',
            'DEAD_LETTER',
            'DISMISSED'
        ));

ALTER TABLE provider_webhook_inbox
    ADD COLUMN conflict_reviewed_at TIMESTAMPTZ,
    ADD COLUMN conflict_reviewed_by BIGINT REFERENCES users(id),
    ADD COLUMN conflict_review_reason TEXT,
    ADD COLUMN conflict_review_evidence TEXT,
    ADD CONSTRAINT ck_provider_webhook_conflict_review CHECK (
        (conflict_reviewed_at IS NULL
            AND conflict_reviewed_by IS NULL
            AND conflict_review_reason IS NULL
            AND conflict_review_evidence IS NULL)
        OR (conflict_reviewed_at IS NOT NULL
            AND conflict_reviewed_by IS NOT NULL
            AND conflict_review_reason IS NOT NULL
            AND length(trim(conflict_review_reason)) >= 10
            AND conflict_review_evidence IS NOT NULL
            AND length(trim(conflict_review_evidence)) >= 3)
    );

CREATE INDEX idx_provider_webhook_inbox_dead_letter
    ON provider_webhook_inbox(id DESC)
    WHERE status = 'DEAD_LETTER';

CREATE INDEX idx_provider_webhook_inbox_unreviewed_conflicts
    ON provider_webhook_inbox(id DESC)
    WHERE conflict_count > 0 AND conflict_reviewed_at IS NULL;

CREATE TABLE provider_webhook_admin_events (
    id                          BIGSERIAL PRIMARY KEY,
    provider_webhook_inbox_id   BIGINT NOT NULL REFERENCES provider_webhook_inbox(id),
    actor_user_id               BIGINT NOT NULL REFERENCES users(id),
    action                      TEXT NOT NULL CHECK (
        action IN ('REPLAY_REQUESTED', 'DISMISSED_WITH_REASON', 'CONFLICT_REVIEWED')
    ),
    reason                      TEXT NOT NULL CHECK (length(trim(reason)) >= 10),
    evidence_reference          TEXT NOT NULL CHECK (length(trim(evidence_reference)) >= 3),
    previous_error_code         TEXT,
    previous_attempts           INTEGER NOT NULL CHECK (previous_attempts >= 0),
    previous_conflict_count     INTEGER NOT NULL CHECK (previous_conflict_count >= 0),
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_provider_webhook_admin_events_inbox
    ON provider_webhook_admin_events(provider_webhook_inbox_id, id);

CREATE FUNCTION prevent_provider_webhook_admin_event_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'provider webhook admin events are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER provider_webhook_admin_events_are_immutable
BEFORE UPDATE OR DELETE ON provider_webhook_admin_events
FOR EACH ROW EXECUTE FUNCTION prevent_provider_webhook_admin_event_mutation();

CREATE TABLE payment_intent_review_events (
    id                  BIGSERIAL PRIMARY KEY,
    payment_intent_id   UUID NOT NULL REFERENCES payment_intents(id),
    action              TEXT NOT NULL CHECK (
        action IN ('OPENED', 'REASON_UPDATED', 'DISMISSED_WITH_REASON')
    ),
    actor_user_id       BIGINT REFERENCES users(id),
    reason              TEXT NOT NULL,
    evidence_reference  TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_payment_intent_review_event_actor CHECK (
        (action IN ('OPENED', 'REASON_UPDATED') AND actor_user_id IS NULL
            AND evidence_reference IS NULL)
        OR (action = 'DISMISSED_WITH_REASON' AND actor_user_id IS NOT NULL
            AND length(trim(reason)) >= 10
            AND evidence_reference IS NOT NULL
            AND length(trim(evidence_reference)) >= 3)
    )
);

CREATE INDEX idx_payment_intent_review_events_intent
    ON payment_intent_review_events(payment_intent_id, id DESC);

INSERT INTO payment_intent_review_events (
    payment_intent_id, action, reason
)
SELECT id,
       'OPENED',
       COALESCE(NULLIF(trim(review_reason), ''),
                'Review reason was not recorded before this review workflow')
  FROM payment_intents
 WHERE status = 'REVIEW_REQUIRED';

CREATE FUNCTION prevent_payment_intent_review_event_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'payment intent review events are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER payment_intent_review_events_are_immutable
BEFORE UPDATE OR DELETE ON payment_intent_review_events
FOR EACH ROW EXECUTE FUNCTION prevent_payment_intent_review_event_mutation();
