-- Inventory service schema (docs/design.md, section 6). Never edit after commit; add V2__... instead.

CREATE TABLE products (
    id         VARCHAR(64)   NOT NULL,
    name       VARCHAR(200)  NOT NULL,
    price      DECIMAL(12,2) NOT NULL,
    currency   CHAR(3)       NOT NULL,
    -- units that can still be reserved. The CHECK is the last line of defence: even a buggy UPDATE cannot make it
    -- negative, MySQL rejects the statement instead.
    available  INT           NOT NULL,
    updated_at DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_products_available CHECK (available >= 0),
    CONSTRAINT chk_products_price CHECK (price >= 0)
);

-- One row per order Inventory has seen. The primary key on order_id means an order can never get two reservations.
CREATE TABLE reservations (
    order_id     CHAR(36)      NOT NULL,
    customer_id  VARCHAR(64)   NOT NULL,
    status       VARCHAR(20)   NOT NULL,
    total_amount DECIMAL(12,2) NOT NULL,
    currency     CHAR(3)       NOT NULL,
    created_at   DATETIME(6)   NOT NULL,
    updated_at   DATETIME(6)   NOT NULL,
    PRIMARY KEY (order_id),
    CONSTRAINT chk_reservations_status
        CHECK (status IN ('RESERVED', 'REJECTED', 'COMMITTED', 'RELEASED', 'CANCELLED'))
);

CREATE TABLE reservation_items (
    order_id   CHAR(36)    NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    quantity   INT         NOT NULL,
    PRIMARY KEY (order_id, product_id),
    CONSTRAINT fk_reservation_items_reservation FOREIGN KEY (order_id) REFERENCES reservations (order_id),
    CONSTRAINT chk_reservation_items_quantity CHECK (quantity > 0)
);

CREATE TABLE outbox (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    event_id     CHAR(36)     NOT NULL,
    topic        VARCHAR(100) NOT NULL,
    message_key  VARCHAR(64)  NOT NULL,
    event_type   VARCHAR(50)  NOT NULL,
    payload      MEDIUMTEXT   NOT NULL, -- exact bytes sent to Kafka (a JSON column would rewrite numbers)
    created_at   DATETIME(6)  NOT NULL,
    published_at DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event_id (event_id),
    INDEX idx_outbox_unpublished (published_at, id)
);

CREATE TABLE processed_events (
    event_id     CHAR(36)    NOT NULL,
    event_type   VARCHAR(50) NOT NULL,
    processed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (event_id)
);
