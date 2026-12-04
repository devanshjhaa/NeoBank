INSERT INTO chart_of_accounts (account_code, account_name, account_type, normal_side)
VALUES (
    'PROCESSOR_CLEARING_RECEIVABLE',
    'Processor clearing receivable',
    'ASSET',
    'DEBIT'
);

ALTER TABLE payment_intents
    DROP CONSTRAINT payment_intents_status_check;

ALTER TABLE payment_intents
    ADD CONSTRAINT ck_payment_intent_status
        CHECK (status IN (
            'ORDER_CREATING',
            'ORDER_CREATED',
            'ORDER_UNKNOWN',
            'CAPTURED_PENDING_POSTING',
            'CAPTURED_POSTED',
            'REVIEW_REQUIRED',
            'FAILED'
        ));
