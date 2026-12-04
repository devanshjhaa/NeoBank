ALTER TABLE provider_webhook_inbox
    ADD COLUMN last_error_code TEXT,
    ADD COLUMN last_error_at TIMESTAMPTZ,
    ADD COLUMN conflict_count INTEGER NOT NULL DEFAULT 0 CHECK (conflict_count >= 0),
    ADD COLUMN last_conflict_payload_sha256 CHAR(64),
    ADD COLUMN last_conflict_at TIMESTAMPTZ;

CREATE INDEX idx_provider_webhook_inbox_expired_lease
    ON provider_webhook_inbox(lease_until)
    WHERE status = 'PROCESSING';
