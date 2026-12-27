package dev.concord.messaging.kafka;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Retry tuning for failed Kafka records, under {@code concord.kafka.retry} in application.yml. Pauses grow from
 * {@code initialInterval} by {@code multiplier}, never above {@code maxInterval}; after {@code maxElapsed} the record
 * goes to the dead-letter topic. Tests shorten these so a "keeps failing" record reaches the DLT in seconds.
 */
@ConfigurationProperties("concord.kafka.retry")
public record KafkaRetryProperties(
        @DefaultValue("1s") Duration initialInterval,
        @DefaultValue("2.0") double multiplier,
        @DefaultValue("30s") Duration maxInterval,
        @DefaultValue("5m") Duration maxElapsed) {
}
