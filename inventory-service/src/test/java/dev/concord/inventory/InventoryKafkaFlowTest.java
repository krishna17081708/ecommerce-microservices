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
