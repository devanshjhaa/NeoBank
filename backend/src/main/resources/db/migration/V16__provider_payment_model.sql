CREATE TABLE payment_intents (
    id                  UUID PRIMARY KEY,
    user_id             BIGINT NOT NULL REFERENCES users(id),
    amount_paise        BIGINT NOT NULL CHECK (amount_paise >= 100),
    currency            CHAR(3) NOT NULL CHECK (currency = 'INR'),
    status              TEXT NOT NULL CHECK (
        status IN (
            'ORDER_CREATING',
            'ORDER_CREATED',
            'ORDER_UNKNOWN',
            'CAPTURED_PENDING_POSTING',
            'REVIEW_REQUIRED',
            'FAILED'
        )
    ),
    idempotency_key     TEXT NOT NULL,
    request_hash        CHAR(64) NOT NULL,
    review_reason       TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_payment_intent_user_key UNIQUE (user_id, idempotency_key)
);

CREATE INDEX idx_payment_intents_user_created
    ON payment_intents(user_id, created_at DESC, id DESC);

CREATE TABLE provider_orders (
    id                  BIGSERIAL PRIMARY KEY,
    payment_intent_id   UUID NOT NULL UNIQUE REFERENCES payment_intents(id),
    provider            TEXT NOT NULL CHECK (provider = 'RAZORPAY'),
    provider_order_id   TEXT NOT NULL UNIQUE,
    amount_paise        BIGINT NOT NULL CHECK (amount_paise >= 100),
    currency            CHAR(3) NOT NULL CHECK (currency = 'INR'),
    receipt             TEXT NOT NULL UNIQUE,
    provider_status     TEXT NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE payment_attempts (
    id                          BIGSERIAL PRIMARY KEY,
    payment_intent_id           UUID NOT NULL REFERENCES payment_intents(id),
    provider_order_id           BIGINT NOT NULL REFERENCES provider_orders(id),
    provider_payment_id         TEXT NOT NULL UNIQUE,
    amount_paise                BIGINT NOT NULL CHECK (amount_paise > 0),
    currency                    CHAR(3) NOT NULL,
    attempt_status              TEXT NOT NULL CHECK (
        attempt_status IN ('AUTHORIZED', 'FAILED', 'CAPTURED', 'REVIEW_REQUIRED')
    ),
    provider_status             TEXT NOT NULL,
    checkout_signature_verified BOOLEAN NOT NULL,
    provider_status_checked_at  TIMESTAMPTZ NOT NULL,
    captured_at                 TIMESTAMPTZ,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_payment_attempt_currency CHECK (currency = 'INR')
);

CREATE INDEX idx_payment_attempts_intent ON payment_attempts(payment_intent_id);

CREATE TABLE provider_webhook_inbox (
    id                  BIGSERIAL PRIMARY KEY,
    provider            TEXT NOT NULL CHECK (provider = 'RAZORPAY'),
    provider_event_id   TEXT NOT NULL,
    event_type          TEXT NOT NULL,
    payload_sha256      CHAR(64) NOT NULL,
    raw_payload         BYTEA NOT NULL,
    signature_verified  BOOLEAN NOT NULL,
    status              TEXT NOT NULL CHECK (
        status IN ('RECEIVED', 'PROCESSING', 'RETRY', 'PROCESSED', 'DEAD_LETTER')
    ),
    attempts            INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at     TIMESTAMPTZ,
    lease_owner         TEXT,
    lease_until         TIMESTAMPTZ,
    received_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at        TIMESTAMPTZ,
    CONSTRAINT uq_provider_webhook_event UNIQUE (provider, provider_event_id)
);

CREATE INDEX idx_provider_webhook_inbox_ready
    ON provider_webhook_inbox(status, next_attempt_at, received_at);
