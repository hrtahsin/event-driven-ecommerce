CREATE TABLE checkout_receipts (
    customer_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL CHECK (length(request_fingerprint) = 64),
    order_id UUID NOT NULL UNIQUE REFERENCES orders (id),
    response JSONB NOT NULL CHECK (jsonb_typeof(response) = 'object'),
    PRIMARY KEY (customer_id, idempotency_key)
);
