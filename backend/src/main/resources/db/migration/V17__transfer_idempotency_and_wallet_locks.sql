ALTER TABLE transactions
    ADD COLUMN request_hash TEXT,
    DROP CONSTRAINT IF EXISTS transactions_idempotency_key_key;

ALTER TABLE transactions
    ADD CONSTRAINT ck_transactions_request_hash
        CHECK (request_hash IS NULL OR request_hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT uq_transactions_sender_idempotency_key
        UNIQUE (sender_id, idempotency_key);
