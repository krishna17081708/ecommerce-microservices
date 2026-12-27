package dev.concord.notification;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.OrderCreated;
import dev.concord.events.OrderLineItem;
import dev.concord.events.Topics;
import dev.concord.notification.notification.NotificationRepository;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Through real Kafka: order.events in → notifications out, the GET API, and proof that the parts of the shared
 * messaging module this service picks (inbox, dead-letter handling, correlation-id logging) are really wired in,
 * since it scans only some of its packages.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "spring.datasource.password=unused-replaced-by-testcontainers")
class NotificationKafkaFlowTest {

    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired NotificationRepository notifications;
    @Autowired ObjectMapper objectMapper;
    @Autowired KafkaContainer kafka;
    @Autowired WebApplicationContext context;

    @Test
    void finalEventFromKafka_isOneNotification_evenIfDeliveredTwice_andOrderCreatedIsSkipped(CapturedOutput output)
            throws Exception {
        UUID orderId = UUID.randomUUID();
        String customer = "cust-k-" + UUID.randomUUID().toString().substring(0, 8);
        EventEnvelope<OrderCreated> created = EventEnvelope.of(EventTypes.ORDER_CREATED, orderId, "corr-k1",
                new OrderCreated(customer, List.of(new OrderLineItem("cap-black", 1, new BigDecimal("499.00"))),
                        new BigDecimal("499.00"), "INR"));
        var confirmed = NotificationServiceTest.confirmed(orderId, customer, "499.00");

        send(created, EventTypes.ORDER_CREATED);
        send(confirmed, EventTypes.ORDER_CONFIRMED);
        send(confirmed, EventTypes.ORDER_CONFIRMED); // redelivery, as after a crash

        waitUntil(() -> output.getOut().contains("Duplicate OrderConfirmed " + confirmed.eventId()), "the duplicate");
        assertThat(notifications.findByOrderId(orderId.toString())).hasSize(1);
        // M9 admin views: the notification, and the skipped redelivery counted in the inbox
        MockMvc admin = MockMvcBuilders.webAppContextSetup(context).build();
        admin.perform(get("/admin/notifications")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[?(@.orderId == '" + orderId + "')].type").value("ORDER_CONFIRMED"));
        admin.perform(get("/admin/processed").param("eventId", confirmed.eventId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].duplicateCount").value(1));
        assertThat(output.getOut()).containsPattern("\\[corr=" + confirmed.correlationId() + " order=" + orderId
                + "\\].*EMAIL to customer " + customer + " \\[ORDER_CONFIRMED\\]");

        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        mvc.perform(get("/notifications").header("X-Customer-Id", customer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].orderId").value(orderId.toString()))
                .andExpect(jsonPath("$[0].type").value("ORDER_CONFIRMED"));
        mvc.perform(get("/notifications").header("X-Customer-Id", "someone-else"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/notifications")).andExpect(status().isBadRequest());
        mvc.perform(get("/notifications").header("X-Customer-Id", customer).param("limit", "0"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void notificationsAreListedNewestFirst() throws Exception {
        String customer = "cust-order-" + UUID.randomUUID().toString().substring(0, 8);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        send(NotificationServiceTest.confirmed(first, customer, "1.00"), EventTypes.ORDER_CONFIRMED);
        waitUntil(() -> !notifications.findByOrderId(first.toString()).isEmpty(), "first notification");
        send(NotificationServiceTest.cancelled(second, customer, CancelReason.OUT_OF_STOCK), EventTypes.ORDER_CANCELLED);
        waitUntil(() -> !notifications.findByOrderId(second.toString()).isEmpty(), "second notification");

        MockMvcBuilders.webAppContextSetup(context).build()
                .perform(get("/notifications").header("X-Customer-Id", customer))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].orderId").value(second.toString()))
                .andExpect(jsonPath("$[1].orderId").value(first.toString()));
    }

    /** The shared dead-letter handling works here too: a non-JSON OrderConfirmed lands in order.events.DLT. */
    @Test
    void poisonRecordGoesToTheDeadLetterTopic_andTheNextEventIsStillProcessed() throws Exception {
        UUID orderId = UUID.randomUUID();
        ProducerRecord<String, String> poison = new ProducerRecord<>(Topics.ORDER_EVENTS, orderId.toString(), "{nope");
        poison.headers().add(EventTypes.HEADER, EventTypes.ORDER_CONFIRMED.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(poison).get();
        send(NotificationServiceTest.confirmed(orderId, "cust-dlt", "5.00"), EventTypes.ORDER_CONFIRMED);

        waitUntil(() -> !notifications.findByOrderId(orderId.toString()).isEmpty(), "the good event after the poison");
        List<ConsumerRecord<String, String>> dead = new ArrayList<>();
        waitUntil(() -> {
            dead.clear();
            dead.addAll(readAll(Topics.ORDER_EVENTS + ".DLT", orderId.toString()));
            return !dead.isEmpty();
        }, "the poison record in the DLT");
        assertThat(dead).hasSize(1);
        assertThat(dead.getFirst().value()).isEqualTo("{nope");
        assertThat(new String(dead.getFirst().headers().lastHeader("kafka_dlt-original-consumer-group").value(),
                StandardCharsets.UTF_8)).isEqualTo("notification-service");
    }

    // ---------------------------------------------------------------- helpers

    private void send(EventEnvelope<?> event, String type) throws Exception {
        ProducerRecord<String, String> record = new ProducerRecord<>(Topics.ORDER_EVENTS,
                event.orderId().toString(), objectMapper.writeValueAsString(event));
        record.headers().add(EventTypes.HEADER, type.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).get();
    }

    private List<ConsumerRecord<String, String>> readAll(String topic, String key) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            List<ConsumerRecord<String, String>> found = new ArrayList<>();
            while (partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
            }
            return found;
        }
    }

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for " + what);
            }
            Thread.sleep(200);
        }
    }
}
