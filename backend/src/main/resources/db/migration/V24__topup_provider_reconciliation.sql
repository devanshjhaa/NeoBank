ALTER TABLE provider_orders
    ADD COLUMN reconciliation_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN reconciliation_next_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN reconciliation_lease_owner TEXT,
    ADD COLUMN reconciliation_lease_until TIMESTAMPTZ,
    ADD COLUMN reconciliation_last_checked_at TIMESTAMPTZ,
    ADD COLUMN reconciliation_last_error_code TEXT,
    ADD CONSTRAINT ck_provider_order_reconciliation_attempts
        CHECK (reconciliation_attempts >= 0),
    ADD CONSTRAINT ck_provider_order_reconciliation_lease
        CHECK (
            (reconciliation_lease_owner IS NULL AND reconciliation_lease_until IS NULL)
            OR (reconciliation_lease_owner IS NOT NULL AND reconciliation_lease_until IS NOT NULL)
        );

CREATE INDEX idx_provider_orders_reconciliation_due
    ON provider_orders(reconciliation_next_at, reconciliation_lease_until, id);
