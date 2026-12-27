-- Admin service schema (M9). A read model: rebuilt from Kafka if lost (drop the database, reset the consumer group).

-- One row per Kafka record of the four event topics, as the admin service received it. The primary key is the
-- record's position, so reading a record again (a restart before the offset was committed) changes nothing, while
-- the same event sent twice (a redelivery, or the M4 replay proof) shows up as two rows with one event_id.
CREATE TABLE event_log (
    topic           VARCHAR(100) NOT NULL,
    kafka_partition INT          NOT NULL,
    kafka_offset    BIGINT       NOT NULL,
    event_id        CHAR(36)     NULL,      -- NULL only if the value was not a readable envelope
    message_key     VARCHAR(64)  NULL,      -- order id (saga topics) or user id (auth.events)
    event_type      VARCHAR(50)  NULL,
    correlation_id  VARCHAR(64)  NULL,
    occurred_at     DATETIME(6)  NULL,      -- from the envelope: when the producing service created the event
    received_at     DATETIME(6)  NOT NULL,  -- when the admin service read it
    payload         MEDIUMTEXT   NOT NULL,  -- the whole record value, for the trace view
    PRIMARY KEY (topic, kafka_partition, kafka_offset),
    INDEX idx_event_log_key (message_key, occurred_at),
    INDEX idx_event_log_event_id (event_id),
    INDEX idx_event_log_received (received_at)
);

-- One row per record in a dead-letter topic (<topic>.DLT): an event a consumer gave up on after its retries (M4).
CREATE TABLE dead_letters (
    topic             VARCHAR(100)  NOT NULL,   -- e.g. order.events.DLT
    kafka_partition   INT           NOT NULL,
    kafka_offset      BIGINT        NOT NULL,
    original_topic    VARCHAR(100)  NULL,
    consumer_group    VARCHAR(100)  NULL,       -- which service gave up on it
    message_key       VARCHAR(64)   NULL,
    event_id          CHAR(36)      NULL,
    event_type        VARCHAR(50)   NULL,
    exception_class   VARCHAR(300)  NULL,
    exception_message VARCHAR(1000) NULL,
    received_at       DATETIME(6)   NOT NULL,
    payload           MEDIUMTEXT    NOT NULL,
    PRIMARY KEY (topic, kafka_partition, kafka_offset),
    INDEX idx_dead_letters_received (received_at),
    INDEX idx_dead_letters_key (message_key)
);
