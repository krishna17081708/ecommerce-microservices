-- M8.5: Auth publishes UserRegistered through the same transactional outbox as the other services, so a user row and
-- its event commit together (a sign-up can never be lost between "saved" and "published"). Same shape as the other
-- services' outbox tables, because they share the messaging module's entity and publisher.
CREATE TABLE outbox (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    event_id     CHAR(36)     NOT NULL,
    topic        VARCHAR(100) NOT NULL,
    message_key  VARCHAR(64)  NOT NULL,
    event_type   VARCHAR(50)  NOT NULL,
    payload      MEDIUMTEXT   NOT NULL, -- exact bytes sent to Kafka
    created_at   DATETIME(6)  NOT NULL,
    published_at DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event_id (event_id),
    INDEX idx_outbox_unpublished (published_at, id)
);

-- Required by the shared messaging module's entity (Hibernate validates every scanned entity). Auth consumes no events
-- today, so this table stays empty.
CREATE TABLE processed_events (
    event_id        CHAR(36)    NOT NULL,
    event_type      VARCHAR(50) NOT NULL,
    processed_at    DATETIME(6) NOT NULL,
    duplicate_count INT         NOT NULL DEFAULT 0,
    PRIMARY KEY (event_id)
);
