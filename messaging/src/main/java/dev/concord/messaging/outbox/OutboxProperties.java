package dev.concord.messaging.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Outbox tuning, under {@code concord.outbox} in application.yml.
 *
 * @param batchSize        rows sent per transaction. Bigger = faster draining, but locks are held longer.
 * @param sendTimeout      how long to wait for Kafka to acknowledge a batch before giving up (the batch is retried).
 * @param schedulerEnabled turn the background poller off (tests do this to control exactly when publishing happens).
 */
@ConfigurationProperties("concord.outbox")
public record OutboxProperties(
        @DefaultValue("100") int batchSize,
        @DefaultValue("10s") Duration sendTimeout,
        @DefaultValue("true") boolean schedulerEnabled) {
}
