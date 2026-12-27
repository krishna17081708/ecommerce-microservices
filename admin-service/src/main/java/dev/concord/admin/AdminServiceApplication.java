package dev.concord.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * M9 admin service: the read side for the admin dashboard. It reads every Kafka topic into its own event log (the
 * per-order trace), reads the dead-letter topics, asks each service for its health and its internal admin views, and
 * computes the consistency report (design §7) from those views. It owns no business data and publishes no events.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AdminServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdminServiceApplication.class, args);
    }
}
