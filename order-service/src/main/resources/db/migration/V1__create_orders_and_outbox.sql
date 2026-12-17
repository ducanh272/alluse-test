-- Orders placed through the API. One product per order keeps the demo simple.
CREATE TABLE orders (
    id          UUID         PRIMARY KEY,
    product_id  UUID         NOT NULL,
    quantity    INT          NOT NULL CHECK (quantity > 0),
    status      VARCHAR(32)  NOT NULL,
    version     BIGINT       NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL
);

-- Transactional outbox: rows are written in the same transaction as the business change,
-- then published to Kafka by a separate relay (Task 3).
CREATE TABLE outbox (
    id              BIGSERIAL     PRIMARY KEY,      -- insert order = publish order
    event_id        UUID          NOT NULL UNIQUE,  -- consumers use this to skip duplicates
    aggregate_type  VARCHAR(64)   NOT NULL,         -- 'Order'
    aggregate_id    VARCHAR(64)   NOT NULL,         -- order id, used as the Kafka message key
    event_type      VARCHAR(64)   NOT NULL,         -- 'OrderCreated'
    topic           VARCHAR(128)  NOT NULL,         -- 'order-events'
    payload         JSONB         NOT NULL,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ,                    -- NULL until the relay has published the row
    attempts        INT           NOT NULL DEFAULT 0,
    last_error      TEXT
);

-- Keeps the relay's "find unpublished rows" query fast; the index only holds unpublished rows.
CREATE INDEX idx_outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
