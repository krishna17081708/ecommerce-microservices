package dev.concord.inventory;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.events.Topics;
import dev.concord.inventory.product.Product;
import dev.concord.inventory.product.ProductRepository;
import dev.concord.inventory.reservation.ReservationRepository;
import dev.concord.messaging.outbox.OutboxPublisher;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.BooleanSupplier;

import static dev.concord.inventory.InventoryTestSupport.line;
import static dev.concord.inventory.InventoryTestSupport.orderCreated;
import static dev.concord.inventory.InventoryTestSupport.uniqueProductId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Through real Kafka: OrderCreated in → reservation → StockReserved out (via the outbox). Plus the products API. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class InventoryKafkaFlowTest {

    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired OutboxPublisher publisher;
    @Autowired ProductRepository products;
    @Autowired ReservationRepository reservations;
    @Autowired ObjectMapper objectMapper;
    @Autowired KafkaContainer kafka;
    @Autowired WebApplicationContext context;

    @Test
    void orderCreatedFromKafka_isReserved_andStockReservedIsPublishedOnce_evenIfDeliveredTwice() throws Exception {
        String p = uniqueProductId("kafka");
        products.save(new Product(p, "Kafka item", new BigDecimal("100.00"), "INR", 4));
        EventEnvelope<OrderCreated> event = orderCreated(line(p, 3));
        String orderId = event.orderId().toString();

        // the same event twice, as Kafka may do after a crash
        send(event);
        send(event);

        waitUntil(() -> reservations.existsById(orderId), "reservation for " + orderId);
        Thread.sleep(1_000); // give the duplicate time to arrive and be ignored
        while (publisher.publishBatch() > 0) {
            // drain
        }

        assertThat(products.findById(p).orElseThrow().getAvailable()).isEqualTo(1);
        List<ConsumerRecord<String, String>> out = readAll(Topics.INVENTORY_EVENTS, orderId);
        assertThat(out).hasSize(1);
        assertThat(new String(out.getFirst().headers().lastHeader(EventTypes.HEADER).value(), StandardCharsets.UTF_8))
                .isEqualTo(EventTypes.STOCK_RESERVED);
        JsonNode json = objectMapper.readTree(out.getFirst().value());
        assertThat(json.get("correlationId").asString()).isEqualTo(event.correlationId());

        // M9 admin views: stock reconciles on Inventory's own data, the inbox shows the skipped redelivery
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        mvc.perform(get("/admin/stock")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.productId == '" + p + "')].stockReceived").value(4))
                .andExpect(jsonPath("$[?(@.productId == '" + p + "')].available").value(1))
                .andExpect(jsonPath("$[?(@.productId == '" + p + "')].reserved").value(3))
                .andExpect(jsonPath("$[?(@.productId == '" + p + "')].reconciles").value(true));
        mvc.perform(get("/admin/processed").param("eventId", event.eventId().toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].eventType").value(EventTypes.ORDER_CREATED))
                .andExpect(jsonPath("$.rows[0].duplicateCount").value(1));
        mvc.perform(get("/admin/reservations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[?(@.orderId == '" + orderId + "')].status").value("RESERVED"));
        mvc.perform(get("/admin/outbox")).andExpect(status().isOk())
                .andExpect(jsonPath("$.unpublished").value(0))
                .andExpect(jsonPath("$.rows[?(@.messageKey == '" + orderId + "')].eventType").value(EventTypes.STOCK_RESERVED));
    }

    /**
     * M4: a record that can never be processed (here: not JSON) goes to order.events.DLT with the exception in its
     * headers, and the partition keeps moving: a valid event for the same key (same partition) sent right after it is
     * processed normally. Before M4 it would only have been logged and skipped.
     */
    @Test
    void poisonRecordGoesToTheDeadLetterTopic_andTheNextEventOnThePartitionIsStillProcessed() throws Exception {
        String p = uniqueProductId("dlt");
        products.save(new Product(p, "DLT item", new BigDecimal("100.00"), "INR", 5));
        EventEnvelope<OrderCreated> good = orderCreated(line(p, 1));
        String key = good.orderId().toString();

        ProducerRecord<String, String> poison = new ProducerRecord<>(Topics.ORDER_EVENTS, key, "{not json");
        poison.headers().add(EventTypes.HEADER, EventTypes.ORDER_CREATED.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(poison).get();
        send(good);

        waitUntil(() -> reservations.existsById(key), "the good event after the poison one");
        List<ConsumerRecord<String, String>> dead = readAllEventually(Topics.ORDER_EVENTS + ".DLT", key);
        assertThat(dead).hasSize(1);
        ConsumerRecord<String, String> record = dead.getFirst();
        assertThat(record.value()).isEqualTo("{not json");
        assertThat(header(record, EventTypes.HEADER)).isEqualTo(EventTypes.ORDER_CREATED); // original headers kept
        assertThat(header(record, "kafka_dlt-exception-fqcn")).contains("ListenerExecutionFailedException");
        assertThat(header(record, "kafka_dlt-original-topic")).isEqualTo(Topics.ORDER_EVENTS);
    }

    /** M4: while an event is handled, every log line carries its correlation id and order id. */
    @Test
    void logLinesWhileHandlingAnEventCarryItsCorrelationId(CapturedOutput output) throws Exception {
        String p = uniqueProductId("log");
        products.save(new Product(p, "Log item", new BigDecimal("100.00"), "INR", 5));
        EventEnvelope<OrderCreated> event = orderCreated(line(p, 1));

        send(event);
        waitUntil(() -> reservations.existsById(event.orderId().toString()), "reservation");

        assertThat(output.getOut()).contains("[corr=" + event.correlationId() + " order=" + event.orderId() + "]")
                .containsPattern("corr=" + event.correlationId() + " order=" + event.orderId()
                        + "\\].*Reserved stock for order");
    }

    @Test
    void productsApiReturnsRequestedIdsAndSkipsUnknownOnes() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        // tshirt-blue and cap-black come from the demo seed (db/seed)
        mvc.perform(get("/products").param("ids", "tshirt-blue,cap-black,does-not-exist"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.id=='tshirt-blue')].price").value(999.0));
        mvc.perform(get("/products/does-not-exist")).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- helpers

    private void send(EventEnvelope<OrderCreated> event) throws Exception {
        ProducerRecord<String, String> record = new ProducerRecord<>(Topics.ORDER_EVENTS,
                event.orderId().toString(), objectMapper.writeValueAsString(event));
        record.headers().add(EventTypes.HEADER, EventTypes.ORDER_CREATED.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).get();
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

    private static String header(ConsumerRecord<String, String> record, String name) {
        var h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    /** The DLT record is written asynchronously after the failure: poll the topic until it shows up. */
    private List<ConsumerRecord<String, String>> readAllEventually(String topic, String key) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        List<ConsumerRecord<String, String>> found;
        do {
            found = readAll(topic, key);
            if (!found.isEmpty()) {
                return found;
            }
            Thread.sleep(500);
        } while (System.currentTimeMillis() < deadline);
        return found;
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
