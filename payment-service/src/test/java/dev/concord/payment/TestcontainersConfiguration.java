package dev.concord.payment;

import dev.concord.events.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;

/** Real MySQL and Kafka (same versions as docker-compose.yml). Topics are created before listeners start. */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    MySQLContainer mysql() {
        return new MySQLContainer("mysql:8.4");
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer("apache/kafka:4.4.0");
    }

    @Bean
    NewTopic orderEvents() {
        return new NewTopic(Topics.ORDER_EVENTS, 3, (short) 1);
    }

    @Bean
    NewTopic inventoryEvents() {
        return new NewTopic(Topics.INVENTORY_EVENTS, 3, (short) 1);
    }

    @Bean
    NewTopic paymentEvents() {
        return new NewTopic(Topics.PAYMENT_EVENTS, 3, (short) 1);
    }

    @Bean
    NewTopic authEvents() {
        return new NewTopic(Topics.AUTH_EVENTS, 3, (short) 1);
    }

    // dead-letter topics (M4): same partition count as their source topics
    @Bean
    NewTopic authEventsDlt() {
        return new NewTopic(Topics.AUTH_EVENTS + ".DLT", 3, (short) 1);
    }

    @Bean
    NewTopic orderEventsDlt() {
        return new NewTopic(Topics.ORDER_EVENTS + ".DLT", 3, (short) 1);
    }

    @Bean
    NewTopic inventoryEventsDlt() {
        return new NewTopic(Topics.INVENTORY_EVENTS + ".DLT", 3, (short) 1);
    }

    @Bean
    NewTopic paymentEventsDlt() {
        return new NewTopic(Topics.PAYMENT_EVENTS + ".DLT", 3, (short) 1);
    }
}
