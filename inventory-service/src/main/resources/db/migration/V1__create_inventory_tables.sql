-- Stock per product. available_qty can be reserved; reserved_qty is held for orders.
CREATE TABLE inventory (
    product_id     UUID    PRIMARY KEY,
    available_qty  INT     NOT NULL CHECK (available_qty >= 0),
    reserved_qty   INT     NOT NULL CHECK (reserved_qty >= 0),
    version        BIGINT  NOT NULL DEFAULT 0
);

-- One row per order, whether the stock was reserved or not. Business failures are stored here
-- as FAILED rows instead of being thrown, so they are never retried or sent to the DLT.
-- product_id has no foreign key to inventory: an order for an unknown product is recorded too.
CREATE TABLE inventory_reservations (
    id              UUID         PRIMARY KEY,
    order_id        UUID         NOT NULL,
    product_id      UUID         NOT NULL,
    quantity        INT          NOT NULL,
    status          VARCHAR(32)  NOT NULL,    -- RESERVED or FAILED
    failure_reason  VARCHAR(64),              -- UNKNOWN_PRODUCT or INSUFFICIENT_STOCK when FAILED
    created_at      TIMESTAMPTZ  NOT NULL,
    UNIQUE (order_id, product_id)
);

-- Inbox: the IDs of events already applied. Written in the same transaction as the reservation,
-- so an event is either fully applied and recorded, or neither.
CREATE TABLE processed_events (
    consumer_name  VARCHAR(64)  NOT NULL,
    event_id       UUID         NOT NULL,
    event_type     VARCHAR(64)  NOT NULL,
    processed_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);
