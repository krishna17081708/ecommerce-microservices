package dev.concord.inventory;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Scans {@code dev.concord} so the shared messaging module (outbox, processed events) is included. */
@SpringBootApplication(scanBasePackages = "dev.concord")
@EntityScan("dev.concord")
@EnableJpaRepositories("dev.concord")
@ConfigurationPropertiesScan("dev.concord")
@EnableScheduling // runs the outbox poller
public class InventoryServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(InventoryServiceApplication.class, args);
    }
}
