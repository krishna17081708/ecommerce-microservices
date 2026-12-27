package dev.concord.auth;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scans {@code dev.concord} so the shared messaging module (outbox and its publisher) is included: since M8.5 a
 * sign-up publishes {@code UserRegistered}. Auth only produces events; it consumes none.
 */
@SpringBootApplication(scanBasePackages = "dev.concord")
@EntityScan("dev.concord")
@EnableJpaRepositories("dev.concord")
@ConfigurationPropertiesScan("dev.concord")
@EnableScheduling // runs the outbox poller
public class AuthServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AuthServiceApplication.class, args);
    }
}
