package dev.concord.order;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scans {@code dev.concord} (not just {@code dev.concord.order}) so the shared messaging module's components,
 * entities, repositories and properties (outbox, processed events) are picked up too.
 */
@SpringBootApplication(scanBasePackages = "dev.concord")
@EntityScan("dev.concord")
@EnableJpaRepositories("dev.concord")
@ConfigurationPropertiesScan("dev.concord")
@EnableScheduling // runs the outbox poller
public class OrderServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrderServiceApplication.class, args);
    }
}
