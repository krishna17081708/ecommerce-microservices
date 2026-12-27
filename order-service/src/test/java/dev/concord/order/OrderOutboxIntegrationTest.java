package dev.concord.order;

import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxPublisher;
import dev.concord.messaging.outbox.OutboxRepository;
import dev.concord.messaging.outbox.OutboxWriter;
import dev.concord.order.api.CorrelationIdFilter;
import dev.concord.order.catalog.CatalogUnavailableException;
import dev.concord.order.catalog.ProductCatalog;
import dev.concord.order.catalog.ProductInfo;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderLine;
import dev.concord.order.domain.OrderRepository;
import dev.concord.events.EventEnvelope;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 "done when": an order produces exactly one Kafka event, even if the app stops between saving the order and
 * publishing the event. Runs against real MySQL and Kafka (Testcontainers).
 *
 * <p>The background poller is switched off, so each test decides exactly when publishing happens.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.order.timeout.checker-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class OrderOutboxIntegrationTest {

    @Autowired WebApplicationContext context;
    @Autowired OutboxPublisher publisher;
    @Autowired OutboxWriter outboxWriter;
    @Autowired OutboxRepository outboxRepository;
    @Autowired OrderRepository orderRepository;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired ObjectMapper objectMapper;
    @Autowired KafkaContainer kafka;
    @Autowired CorrelationIdFilter correlationIdFilter;

    @MockitoBean ProductCatalog productCatalog;

    MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationIdFilter).build();
        given(productCatalog.findByIds(any())).willReturn(Map.of(
                "p-1", new ProductInfo("p-1", "Blue T-shirt", new BigDecimal("999.00"), "INR"),
                "p-2", new ProductInfo("p-2", "Cap", new BigDecimal("1500.00"), "INR")));
        createTopicIfMissing();
    }

    @Test
    void placingAnOrderSavesItPendingWithOneUnpublishedOutboxRow() throws Exception {
        String orderId = placeOrder("cust-a");

        Order order = orderRepository.findById(orderId).orElseThrow();
        assertThat(order.getStatus().name()).isEqualTo("PENDING");
        assertThat(order.getTotalAmount()).isEqualByComparingTo("3498.00"); // 2 x 999 + 1 x 1500, from the catalogue

        List<OutboxEvent> rows = outboxRepository.findByMessageKey(orderId);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getEventType()).isEqualTo(EventTypes.ORDER_CREATED);
        assertThat(rows.getFirst().getTopic()).isEqualTo(Topics.ORDER_EVENTS);
        assertThat(rows.getFirst().getPublishedAt()).isNull(); // saved, not yet sent
    }

    @Test
    void eventSavedBeforeAStopIsPublishedExactlyOnceAfterwards() throws Exception {
        // 1. The order and its event commit. The publisher never runs: as if the app stopped right here.
        Placed placed = place("cust-b");
        String orderId = placed.orderId();
        String correlationId = placed.correlationId();
        assertThat(outboxRepository.findByMessageKey(orderId).getFirst().getPublishedAt()).isNull();

        // 2. "After restart": the publisher drains the outbox. Running it again must not send anything twice.
        drainOutbox();
        drainOutbox();

        // 3. Kafka holds exactly one event for this order, with the right key, header and contents.
        List<ConsumerRecord<String, String>> records = readAllFor(orderId);
        assertThat(records).hasSize(1);
        ConsumerRecord<String, String> record = records.getFirst();
        assertThat(new String(record.headers().lastHeader(EventTypes.HEADER).value(), StandardCharsets.UTF_8))
                .isEqualTo(EventTypes.ORDER_CREATED);

        // money must arrive exactly as written: "3498.00", not a floating-point "3498.0"
        assertThat(record.value()).contains("\"totalAmount\":3498.00");
        JsonNode event = objectMapper.readTree(record.value());
        OutboxEvent row = outboxRepository.findByMessageKey(orderId).getFirst();
        assertThat(event.get("eventId").asString()).isEqualTo(row.getEventId());
        assertThat(event.get("eventType").asString()).isEqualTo("OrderCreated");
        assertThat(event.get("eventVersion").asInt()).isEqualTo(1);
        assertThat(event.get("orderId").asString()).isEqualTo(orderId);
        assertThat(event.get("correlationId").asString()).isEqualTo(correlationId);
        assertThat(event.get("payload").get("customerId").asString()).isEqualTo("cust-b");
        assertThat(event.get("payload").get("totalAmount").decimalValue()).isEqualByComparingTo("3498.00");
        assertThat(event.get("payload").get("items")).hasSize(2);
        assertThat(row.getPublishedAt()).isNotNull();
    }

    @Test
    void orderAndEventRollBackTogether() {
        String[] orderId = new String[1];
        transactionTemplate.executeWithoutResult(status -> {
            Order order = orderRepository.save(Order.place("cust-c",
                    List.of(new OrderLine("p-1", "Blue T-shirt", new BigDecimal("999.00"), 1)), "INR"));
            orderId[0] = order.getId();
            outboxWriter.append(Topics.ORDER_EVENTS, EventEnvelope.of(EventTypes.ORDER_CREATED,
                    order.getIdAsUuid(), "corr", "payload"));
            status.setRollbackOnly(); // something failed after both writes
        });
        assertThat(orderRepository.findById(orderId[0])).isEmpty();
        assertThat(outboxRepository.findByMessageKey(orderId[0])).isEmpty();
    }

    @Test
    void outboxWriterRefusesToRunOutsideATransaction() {
        assertThatThrownBy(() -> outboxWriter.append(Topics.ORDER_EVENTS,
                EventEnvelope.of(EventTypes.ORDER_CREATED, UUID.randomUUID(), "corr", "payload")))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void inventoryDownMeans503AndNothingSaved() throws Exception {
        given(productCatalog.findByIds(any())).willThrow(new CatalogUnavailableException("down", null));
        long ordersBefore = orderRepository.count();
        long outboxBefore = outboxRepository.count();

        mvc.perform(post("/orders").header("X-Customer-Id", "cust-d")
                        .contentType(MediaType.APPLICATION_JSON).content(body("p-1", 1)))
                .andExpect(status().isServiceUnavailable());

        assertThat(orderRepository.count()).isEqualTo(ordersBefore);
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    }

    @Test
    void invalidRequestsAreRejected() throws Exception {
        // unknown product
        mvc.perform(post("/orders").header("X-Customer-Id", "cust-e")
                        .contentType(MediaType.APPLICATION_JSON).content(body("nope", 1)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.unknownProductIds[0]").value("nope"));
        // same product twice
        mvc.perform(post("/orders").header("X-Customer-Id", "cust-e").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"productId\":\"p-1\",\"quantity\":1},{\"productId\":\"p-1\",\"quantity\":2}]}"))
                .andExpect(status().isBadRequest());
        // no items
        mvc.perform(post("/orders").header("X-Customer-Id", "cust-e")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}"))
                .andExpect(status().isBadRequest());
        // quantity 0
        mvc.perform(post("/orders").header("X-Customer-Id", "cust-e")
                        .contentType(MediaType.APPLICATION_JSON).content(body("p-1", 0)))
                .andExpect(status().isBadRequest());
        // no customer header
        mvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON).content(body("p-1", 1)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void customersSeeOnlyTheirOwnOrders() throws Exception {
        String orderId = placeOrder("cust-f");
        mvc.perform(get("/orders/" + orderId).header("X-Customer-Id", "cust-f"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(get("/orders/" + orderId).header("X-Customer-Id", "someone-else"))
                .andExpect(status().isNotFound());
    }

    /** M7: "my orders" lists only the caller's orders, newest first, and the limit is bounded. */
    @Test
    void myOrders_listsOnlyMine_newestFirst() throws Exception {
        String customer = "cust-list-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        String first = placeOrder(customer);
        String second = placeOrder(customer);
        placeOrder("someone-else-" + customer);

        mvc.perform(get("/orders").header("X-Customer-Id", customer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].orderId").value(second))
                .andExpect(jsonPath("$[1].orderId").value(first));
        mvc.perform(get("/orders").header("X-Customer-Id", customer).param("limit", "1"))
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/orders").header("X-Customer-Id", customer).param("limit", "101"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/orders")).andExpect(status().isBadRequest());
    }

    @Test
    void unsafeCorrelationIdIsReplaced_andTheIdIsStoredWithTheOrder() throws Exception {
        String tooLong = "x".repeat(65);
        String response = mvc.perform(post("/orders").header("X-Customer-Id", "cust-g")
                        .header("X-Correlation-Id", tooLong)
                        .contentType(MediaType.APPLICATION_JSON).content(body("p-1", 1)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("X-Correlation-Id");
        assertThat(response).isNotEqualTo(tooLong).hasSize(36); // a fresh UUID instead

        Placed placed = place("cust-g");
        assertThat(orderRepository.findById(placed.orderId()).orElseThrow().getCorrelationId())
                .isEqualTo(placed.correlationId());
    }

    // ---------------------------------------------------------------- helpers

    private record Placed(String orderId, String correlationId) {
    }

    private Placed place(String customerId) throws Exception {
        String correlationId = "corr-" + UUID.randomUUID();
        String response = mvc.perform(post("/orders")
                        .header("X-Customer-Id", customerId)
                        .header("X-Correlation-Id", correlationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"productId\":\"p-1\",\"quantity\":2},{\"productId\":\"p-2\",\"quantity\":1}]}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Correlation-Id", correlationId))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        return new Placed(objectMapper.readTree(response).get("orderId").asString(), correlationId);
    }

    private String placeOrder(String customerId) throws Exception {
        return place(customerId).orderId();
    }

    private void drainOutbox() {
        while (publisher.publishBatch() > 0) {
            // keep going until nothing is left
        }
    }

    private static String body(String productId, int quantity) {
        return "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":" + quantity + "}]}";
    }

    private void createTopicIfMissing() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(Topics.ORDER_EVENTS, 3, (short) 1))).all().get();
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw e;
            }
        }
    }

    /** Reads the whole topic from the beginning and keeps the records whose key is this order id. */
    private List<ConsumerRecord<String, String>> readAllFor(String orderId) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = consumer.partitionsFor(Topics.ORDER_EVENTS).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                    if (orderId.equals(r.key())) {
                        found.add(r);
                    }
                });
            }
        }
        return found;
    }
}
