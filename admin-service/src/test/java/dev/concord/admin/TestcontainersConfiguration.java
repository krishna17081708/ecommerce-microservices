package dev.concord.admin;

import dev.concord.events.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;

/** Real MySQL and Kafka (same versions as docker-compose.yml), with every event topic and its dead-letter twin. */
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
    org.springframework.kafka.core.KafkaAdmin.NewTopics topics() {
        java.util.List<NewTopic> topics = new java.util.ArrayList<>();
        for (String t : new String[]{Topics.ORDER_EVENTS, Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS,
                Topics.AUTH_EVENTS}) {
            topics.add(new NewTopic(t, 3, (short) 1));
            topics.add(new NewTopic(t + ".DLT", 3, (short) 1));
        }
        return new org.springframework.kafka.core.KafkaAdmin.NewTopics(topics.toArray(NewTopic[]::new));
    }
}
