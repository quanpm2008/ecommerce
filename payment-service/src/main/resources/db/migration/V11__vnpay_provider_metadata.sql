-- Metadata cho cong thanh toan ngoai (VNPay v2.1.0) va ho tro FAILED khong co provider_transaction_id
ALTER TABLE payments
    ADD COLUMN provider_order_ref VARCHAR(100),
    ADD COLUMN provider_create_date VARCHAR(14);

CREATE UNIQUE INDEX uq_payments_provider_order_ref
    ON payments (provider, provider_order_ref)
    WHERE provider_order_ref IS NOT NULL;

ALTER TABLE payment_collection_observation
    ALTER COLUMN provider_transaction_id DROP NOT NULL;

ALTER TABLE payment_refund_attempts
    ADD COLUMN provider_request_id VARCHAR(64),
    ADD COLUMN provider_create_date VARCHAR(14);

CREATE UNIQUE INDEX uq_refund_attempt_provider_request_id
    ON payment_refund_attempts (provider_request_id)
    WHERE provider_request_id IS NOT NULL;
