package dev.concord.notification;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * Notification only consumes events, so it takes only the parts of the shared messaging module a consumer needs:
 * the inbox ({@code processed_events}), the Kafka error handling (retries + dead-letter topic) and the correlation-id
 * logging. The outbox package is left out on purpose: scanning all of {@code dev.concord} (as the other services do)
 * would start an outbox poller and require an {@code outbox} table that would stay empty forever.
 */
@SpringBootApplication(scanBasePackages = {
        "dev.concord.notification",
        "dev.concord.messaging.inbox",
        "dev.concord.messaging.kafka",
        "dev.concord.messaging.logging"})
@EntityScan({"dev.concord.notification", "dev.concord.messaging.inbox"})
@EnableJpaRepositories({"dev.concord.notification", "dev.concord.messaging.inbox"})
@ConfigurationPropertiesScan({"dev.concord.notification", "dev.concord.messaging.kafka"})
public class NotificationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(NotificationServiceApplication.class, args);
    }
}
