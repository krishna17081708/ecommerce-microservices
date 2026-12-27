-- Payment service schema (docs/design.md, section 6). Never edit after commit; add V2__... instead.

-- Simulated wallets. The CHECK is the last line of defence: even a buggy UPDATE cannot make a balance negative.
CREATE TABLE customer_balances (
    customer_id VARCHAR(64)   NOT NULL,
    balance     DECIMAL(12,2) NOT NULL,
    currency    CHAR(3)       NOT NULL,
    updated_at  DATETIME(6)   NOT NULL,
    PRIMARY KEY (customer_id),
    CONSTRAINT chk_customer_balances_balance CHECK (balance >= 0)
);

-- One row per order Payment has seen. The primary key on order_id means an order can be charged at most once, and it
-- is what makes the cancellation marker work: a CANCELLED_BEFORE_CHARGE row blocks any later charge for that order.
-- amount and currency are NULL only for a marker (OrderCancelled does not carry the amount).
CREATE TABLE payments (
    order_id       CHAR(36)      NOT NULL,
    payment_id     CHAR(36)      NOT NULL,
    customer_id    VARCHAR(64)   NOT NULL,
    amount         DECIMAL(12,2) NULL,
    currency       CHAR(3)       NULL,
    status         VARCHAR(30)   NOT NULL,
    failure_reason VARCHAR(30)   NULL,
    created_at     DATETIME(6)   NOT NULL,
    updated_at     DATETIME(6)   NOT NULL,
    PRIMARY KEY (order_id),
    UNIQUE KEY uk_payments_payment_id (payment_id),
    CONSTRAINT chk_payments_status
        CHECK (status IN ('CHARGED', 'FAILED', 'REFUNDED', 'CANCELLED_BEFORE_CHARGE')),
    CONSTRAINT chk_payments_amount CHECK (amount IS NULL OR amount > 0)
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
    duplicate_count INT      NOT NULL DEFAULT 0, -- redeliveries skipped; also makes duplicates detectable (2 rows)
    PRIMARY KEY (event_id)
);
