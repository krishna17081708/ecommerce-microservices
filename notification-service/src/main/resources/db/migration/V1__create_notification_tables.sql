-- Notification service schema (docs/design.md, section 6). Never edit after commit; add V2__... instead.

-- One row per "email" sent. Two guards against duplicates, besides the inbox (processed_events):
--   uk_notifications_event_id     one notification per event (which event caused it is kept for tracing);
--   uk_notifications_order_type   one notification of each kind per order, even if a bug upstream emitted a second,
--                                 different OrderConfirmed for the same order (the inbox can't see that: new eventId).
CREATE TABLE notifications (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    event_id    CHAR(36)     NOT NULL,
    order_id    CHAR(36)     NOT NULL,
    customer_id VARCHAR(64)  NOT NULL,
    type        VARCHAR(30)  NOT NULL,
    message     TEXT         NOT NULL,
    created_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notifications_event_id (event_id),
    UNIQUE KEY uk_notifications_order_type (order_id, type),
    INDEX idx_notifications_customer_created (customer_id, created_at),
    CONSTRAINT chk_notifications_type CHECK (type IN ('ORDER_CONFIRMED', 'ORDER_CANCELLED'))
);

-- No outbox table: Notification publishes nothing.
CREATE TABLE processed_events (
    event_id     CHAR(36)    NOT NULL,
    event_type   VARCHAR(50) NOT NULL,
    processed_at DATETIME(6) NOT NULL,
    duplicate_count INT      NOT NULL DEFAULT 0, -- redeliveries skipped; also makes duplicates detectable (2 rows)
    PRIMARY KEY (event_id)
);
