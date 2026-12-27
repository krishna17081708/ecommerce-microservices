-- Order service schema (docs/design.md, section 6). Flyway runs this once; never edit it after it is committed:
-- add a V2__... file instead.

CREATE TABLE orders (
    id            CHAR(36)      NOT NULL,
    customer_id   VARCHAR(64)   NOT NULL,
    status        VARCHAR(20)   NOT NULL,
    total_amount  DECIMAL(12,2) NOT NULL,
    currency      CHAR(3)       NOT NULL,
    cancel_reason VARCHAR(30)   NULL,
    created_at    DATETIME(6)   NOT NULL,
    updated_at    DATETIME(6)   NOT NULL,
    version       BIGINT        NOT NULL,
    PRIMARY KEY (id),
    -- the stuck-order checker (M4) scans PENDING orders by age
    INDEX idx_orders_status_created (status, created_at),
    -- "my orders" page
    INDEX idx_orders_customer_created (customer_id, created_at),
    CONSTRAINT chk_orders_status CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED')),
    CONSTRAINT chk_orders_total CHECK (total_amount >= 0)
);

-- Snapshot of each product at order time (decision D7): later price changes never alter an existing order.
CREATE TABLE order_items (
    order_id     CHAR(36)      NOT NULL,
    product_id   VARCHAR(64)   NOT NULL,
    product_name VARCHAR(200)  NOT NULL,
    unit_price   DECIMAL(12,2) NOT NULL,
    quantity     INT           NOT NULL,
    PRIMARY KEY (order_id, product_id),
    CONSTRAINT fk_order_items_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT chk_order_items_quantity CHECK (quantity > 0),
    CONSTRAINT chk_order_items_price CHECK (unit_price >= 0)
);

-- Transactional outbox: written in the same transaction as the business change, published later by the poller.
CREATE TABLE outbox (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    event_id     CHAR(36)     NOT NULL,
    topic        VARCHAR(100) NOT NULL,
    message_key  VARCHAR(64)  NOT NULL,
    event_type   VARCHAR(50)  NOT NULL,
    payload      JSON         NOT NULL,
    created_at   DATETIME(6)  NOT NULL,
    published_at DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event_id (event_id),
    -- the poller asks for "unpublished, oldest first"
    INDEX idx_outbox_unpublished (published_at, id)
);

-- Idempotent consumers (used from M3): one row per event already handled.
CREATE TABLE processed_events (
    event_id     CHAR(36)    NOT NULL,
    event_type   VARCHAR(50) NOT NULL,
    processed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (event_id)
);
