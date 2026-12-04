ALTER TABLE payment_intents
    ADD COLUMN order_recovery_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN order_recovery_next_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN order_recovery_lease_owner TEXT,
    ADD COLUMN order_recovery_lease_until TIMESTAMPTZ,
    ADD COLUMN order_recovery_last_checked_at TIMESTAMPTZ,
    ADD COLUMN order_recovery_last_error_code TEXT,
    ADD CONSTRAINT ck_payment_intent_order_recovery_attempts
        CHECK (order_recovery_attempts >= 0),
    ADD CONSTRAINT ck_payment_intent_order_recovery_lease
        CHECK (
            (order_recovery_lease_owner IS NULL AND order_recovery_lease_until IS NULL)
            OR (order_recovery_lease_owner IS NOT NULL AND order_recovery_lease_until IS NOT NULL)
        );

CREATE INDEX idx_payment_intents_unknown_order_recovery_due
    ON payment_intents(order_recovery_next_at, order_recovery_lease_until, id)
    WHERE status = 'ORDER_UNKNOWN';
