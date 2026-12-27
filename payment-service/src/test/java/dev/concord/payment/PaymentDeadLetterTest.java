package dev.concord.payment;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.StockReserved;
import dev.concord.events.Topics;
import dev.concord.payment.balance.CustomerBalance;
import dev.concord.payment.balance.CustomerBalanceRepository;
import dev.concord.payment.payment.PaymentRepository;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M4, through real Kafka: an event that fails with a retryable error every time is retried with backoff, then sent to
 * payment's dead-letter topic. Each failed attempt must roll back completely (the balance is debited, then the
 * payments insert fails). Retry timings are shortened here (production: 1 s growing to 30 s, for 5 minutes).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.kafka.retry.initial-interval=100ms",
        "concord.kafka.retry.max-interval=200ms",
        "concord.kafka.retry.max-elapsed=1s",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class PaymentDeadLetterTest {

    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired CustomerBalanceRepository balances;
    @Autowired PaymentRepository payments;
    @Autowired ObjectMapper objectMapper;
    @Autowired KafkaContainer kafka;

    @Test
    void eventThatKeepsFailing_isRetriedThenDeadLettered_andEveryAttemptRolledBack() throws Exception {
        String customer = "cust-" + UUID.randomUUID();
        balances.save(new CustomerBalance(customer, new BigDecimal("1000.00"), "INR"));
        // "RUPEES" doesn't fit payments.currency CHAR(3): the debit succeeds, then the insert fails ("Data too long")
        EventEnvelope<StockReserved> bad = EventEnvelope.of(EventTypes.STOCK_RESERVED, UUID.randomUUID(), "corr-bad",
                new StockReserved(customer, new BigDecimal("100.00"), "RUPEES"));
        send(bad);

        List<ConsumerRecord<String, String>> dead = readEventually(Topics.INVENTORY_EVENTS + ".DLT",
                bad.orderId().toString());

        assertThat(dead).hasSize(1);
        assertThat(new String(dead.getFirst().headers().lastHeader("kafka_dlt-exception-message").value(),
                StandardCharsets.UTF_8)).contains("Data too long");
        assertThat(balances.findById(customer).orElseThrow().getBalance()).isEqualByComparingTo("1000.00");
        assertThat(payments.findById(bad.orderId().toString())).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private void send(EventEnvelope<StockReserved> event) throws Exception {
        ProducerRecord<String, String> record = new ProducerRecord<>(Topics.INVENTORY_EVENTS,
                event.orderId().toString(), objectMapper.writeValueAsString(event));
        record.headers().add(EventTypes.HEADER, EventTypes.STOCK_RESERVED.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).get();
    }

    private List<ConsumerRecord<String, String>> readEventually(String topic, String key) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            List<ConsumerRecord<String, String>> found = readAll(topic, key);
            if (!found.isEmpty() || System.currentTimeMillis() > deadline) {
                return found;
            }
            Thread.sleep(500);
        }
    }

    private List<ConsumerRecord<String, String>> readAll(String topic, String key) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
            }
        }
        return found;
    }
}
