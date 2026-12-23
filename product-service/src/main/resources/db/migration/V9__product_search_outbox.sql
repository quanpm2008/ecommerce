CREATE TABLE IF NOT EXISTS product_search_outbox (
    outbox_id       bigserial    PRIMARY KEY,
    product_id      uuid         NOT NULL,
    event_type      varchar(40)  NOT NULL,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    next_attempt_at timestamptz  NOT NULL DEFAULT now(),
    lease_id        uuid,
    lease_until     timestamptz,
    published_at    timestamptz,
    attempts        integer      NOT NULL DEFAULT 0,
    last_error      text,
    CHECK ((lease_id IS NULL) = (lease_until IS NULL))
);

CREATE INDEX IF NOT EXISTS ix_product_search_outbox_due
    ON product_search_outbox (next_attempt_at, outbox_id)
    WHERE published_at IS NULL;
