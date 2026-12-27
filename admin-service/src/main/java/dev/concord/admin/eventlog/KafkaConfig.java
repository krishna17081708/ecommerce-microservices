package dev.concord.admin.eventlog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * The admin service retries a failed write (e.g. its own database restarting) a few times, then logs and skips the
 * record. It never publishes to a dead-letter topic: the DLTs belong to the saga, and a dashboard problem must not
 * look like a saga failure. Cost: a record skipped here is missing from the trace until the log is rebuilt.
 */
@Configuration
class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    @Bean
    DefaultErrorHandler adminErrorHandler() {
        return new DefaultErrorHandler((record, e) -> log.error("Event log: skipped {}-{}@{} after retries: {}",
                record.topic(), record.partition(), record.offset(), e.toString()), new FixedBackOff(1000, 5));
    }
}
