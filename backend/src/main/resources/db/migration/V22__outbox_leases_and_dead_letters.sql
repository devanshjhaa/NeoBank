ALTER TABLE outbox_events
    ADD COLUMN event_id UUID NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN status TEXT NOT NULL DEFAULT 'PENDING',
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN lease_owner TEXT,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN last_error_code TEXT,
    ADD COLUMN last_error_at TIMESTAMPTZ,
    ADD COLUMN replay_count INT NOT NULL DEFAULT 0;

UPDATE outbox_events
   SET status = CASE
           WHEN published THEN 'PUBLISHED'
           WHEN retry_count >= 5 THEN 'DEAD_LETTER'
           ELSE 'PENDING'
       END,
       attempt_count = retry_count,
       next_attempt_at = COALESCE(published_at, created_at);

ALTER TABLE outbox_events
    ADD CONSTRAINT uq_outbox_event_id UNIQUE (event_id),
    ADD CONSTRAINT ck_outbox_event_status
        CHECK (status IN ('PENDING', 'CLAIMED', 'PUBLISHED', 'RETRY_WAIT', 'DEAD_LETTER')),
    ADD CONSTRAINT ck_outbox_attempt_count CHECK (attempt_count >= 0),
    ADD CONSTRAINT ck_outbox_replay_count CHECK (replay_count >= 0),
    ADD CONSTRAINT ck_outbox_lease_state CHECK (
        (status = 'CLAIMED' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
        OR (status <> 'CLAIMED' AND lease_owner IS NULL AND lease_until IS NULL)
    );

CREATE INDEX idx_outbox_ready
    ON outbox_events(status, next_attempt_at, id)
    WHERE status IN ('PENDING', 'RETRY_WAIT');

CREATE INDEX idx_outbox_expired_leases
    ON outbox_events(lease_until, id)
    WHERE status = 'CLAIMED';

CREATE TABLE outbox_admin_events (
    id              BIGSERIAL PRIMARY KEY,
    event_id        UUID NOT NULL REFERENCES outbox_events(event_id),
    actor_user_id   BIGINT NOT NULL REFERENCES users(id),
    action          TEXT NOT NULL CHECK (action IN ('REPLAY_REQUESTED')),
    reason          TEXT NOT NULL CHECK (length(trim(reason)) >= 10),
    previous_error_code TEXT,
    previous_attempt_count INT NOT NULL CHECK (previous_attempt_count > 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_outbox_admin_events_event
    ON outbox_admin_events(event_id, created_at, id);

CREATE FUNCTION prevent_outbox_admin_event_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'outbox admin events are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER outbox_admin_events_are_immutable
BEFORE UPDATE OR DELETE ON outbox_admin_events
FOR EACH ROW EXECUTE FUNCTION prevent_outbox_admin_event_mutation();
