package dev.concord.admin;

import dev.concord.admin.consistency.ConsistencyService;
import dev.concord.admin.consistency.ConsistencyService.Report;
import dev.concord.admin.consistency.ConsistencyService.Rule;
import dev.concord.admin.consistency.ConsistencyService.Status;
import dev.concord.admin.trace.TraceService;
import dev.concord.admin.trace.TraceService.Handling;
import dev.concord.admin.trace.TraceService.Trace;
import dev.concord.admin.trace.TraceService.TraceEvent;
import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The admin service against real MySQL and Kafka, with fake services behind its HTTP calls. Each test starts from a
 * small consistent system: one CONFIRMED order (2 caps, 998.00) and one CANCELLED out of stock, with every outbox row,
 * Kafka record and inbox row that the real saga would have produced. Tests then break one thing at a time.
 */
@SpringBootTest(properties = {
        "concord.admin.settle-grace=1s",
        "spring.datasource.password=unused-replaced-by-testcontainers"})
@Import(TestcontainersConfiguration.class)
class AdminServiceTest {

    static final FakeServices fake = new FakeServices();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        for (String name : FakeServices.NAMES) {
            registry.add("concord.admin.services." + name, () -> fake.url(name));
        }
    }

    @AfterAll
    static void stop() {
        fake.stop();
    }

    @Autowired ConsistencyService consistency;
    @Autowired TraceService traces;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired WebApplicationContext context;

    final String o1 = UUID.randomUUID().toString(); // CONFIRMED
    final String o2 = UUID.randomUUID().toString(); // CANCELLED / OUT_OF_STOCK
    final Instant past = Instant.now().minusSeconds(60);
    final Map<String, Event> events = new LinkedHashMap<>();

    record Event(String id, String topic, String key, String type) {
    }

    @BeforeEach
    void consistentSystem() throws Exception {
        fake.reset();
        jdbc.update("DELETE FROM event_log");
        jdbc.update("DELETE FROM dead_letters");
        event("e1", Topics.ORDER_EVENTS, o1, EventTypes.ORDER_CREATED);
        event("e2", Topics.INVENTORY_EVENTS, o1, EventTypes.STOCK_RESERVED);
        event("e3", Topics.PAYMENT_EVENTS, o1, EventTypes.PAYMENT_SUCCEEDED);
        event("e4", Topics.ORDER_EVENTS, o1, EventTypes.ORDER_CONFIRMED);
        event("e5", Topics.ORDER_EVENTS, o2, EventTypes.ORDER_CREATED);
        event("e6", Topics.INVENTORY_EVENTS, o2, EventTypes.STOCK_REJECTED);
        event("e7", Topics.ORDER_EVENTS, o2, EventTypes.ORDER_CANCELLED);

        put("order", "/admin/orders", Map.of("timeoutSeconds", 120, "truncated", false, "rows", List.of(
                order(o1, "CONFIRMED", null, "998.00", "cap-black", 2),
                order(o2, "CANCELLED", "OUT_OF_STOCK", "2499.00", "sneakers-flash", 9))));
        put("order", "/admin/orders/summary", Map.of("total", 2, "byStatus", Map.of("CANCELLED", 1, "CONFIRMED", 1,
                "PENDING", 0), "cancelledByReason", Map.of("OUT_OF_STOCK", 1), "pending", 0, "timeoutSeconds", 120,
                "now", Instant.now().toString()));
        put("order", "/admin/orders/" + o1, order(o1, "CONFIRMED", null, "998.00", "cap-black", 2));
        put("inventory", "/admin/stock", List.of(Map.of("productId", "cap-black", "name", "Black Cap",
                "stockReceived", 30, "available", 28, "reserved", 0, "committed", 2, "reconciles", true)));
        put("inventory", "/admin/reservations", Map.of("truncated", false, "byStatus", Map.of("COMMITTED", 1,
                "REJECTED", 1), "rows", List.of(
                Map.of("orderId", o1, "status", "COMMITTED", "items", List.of(Map.of("productId", "cap-black",
                        "quantity", 2))),
                Map.of("orderId", o2, "status", "REJECTED", "items", List.of()))));
        put("payment", "/admin/payments", Map.of("truncated", false, "byStatus", Map.of(), "rows", List.of(
                payment(o1, "CHARGED", "998.00"), payment(o2, "CANCELLED_BEFORE_CHARGE", null))));
        put("payment", "/admin/wallets", List.of(Map.of("customerId", "cust-alice", "openingBalance", 50000,
                "balance", 49002, "charged", 998, "currency", "INR", "reconciles", true)));
        put("notification", "/admin/notifications", Map.of("truncated", false, "rows", List.of(
                notification(o1, "ORDER_CONFIRMED", "e4"), notification(o2, "ORDER_CANCELLED", "e7"))));
        put("auth", "/admin/users", List.of(Map.of("userId", "cust-alice", "role", "CUSTOMER", "createdAt",
                past.toString()), Map.of("userId", "admin-ops", "role", "ADMIN", "createdAt", past.toString())));
        outbox("order", "e1", "e4", "e5", "e7");
        outbox("inventory", "e2", "e6");
        outbox("payment", "e3");
        outbox("auth");
        processed("order", "e3", "e6");
        processed("inventory", "e1", "e4", "e5", "e7");
        processed("payment", "e2", "e7");
        processed("notification", "e4", "e7");

        for (Event e : events.values()) {
            send(e);
        }
        awaitLogRows(events.size());
        Thread.sleep(1_200); // older than the 1 s grace: now fully judged
    }

    @Test
    void aConsistentSystem_passesAllSixRules() {
        Report report = consistency.check();

        assertThat(report.rules()).extracting(Rule::status).containsOnly(Status.OK);
        assertThat(report.consistent()).isTrue();
        assertThat(report.settledOrders()).isEqualTo(2);
        assertThat(report.kafkaRecords()).isEqualTo(7);
        assertThat(report.warnings()).isEmpty();
    }

    @Test
    void aConfirmedOrderWhosePaymentWasRefunded_breaksRule3_andOnlyRule3() throws Exception {
        put("payment", "/admin/payments", Map.of("truncated", false, "byStatus", Map.of(), "rows", List.of(
                payment(o1, "REFUNDED", "998.00"), payment(o2, "CANCELLED_BEFORE_CHARGE", null))));

        Report report = consistency.check();

        Rule money = report.rules().get(2);
        assertThat(money.status()).isEqualTo(Status.VIOLATED);
        assertThat(money.violations()).anyMatch(v -> v.contains(o1) && v.contains("CONFIRMED but its payment is REFUNDED"));
        assertThat(money.violations()).anyMatch(v -> v.contains("CHARGED payments sum to 0 but CONFIRMED totals to 998.00"));
        assertThat(report.rules()).filteredOn(r -> r.id() != 3).extracting(Rule::status).containsOnly(Status.OK);
    }

    @Test
    void anEventNoServiceHandled_andAMissingNotification_areFound() throws Exception {
        processed("inventory", "e1", "e4", "e5");                  // inventory never handled OrderCancelled e7
        put("notification", "/admin/notifications", Map.of("truncated", false, "rows", List.of(
                notification(o1, "ORDER_CONFIRMED", "e4"))));

        Report report = consistency.check();

        assertThat(report.rules().get(3).violations())
                .anyMatch(v -> v.contains("inventory never handled OrderCancelled " + events.get("e7").id()));
        assertThat(report.rules().get(4).violations())
                .anyMatch(v -> v.contains(o2) && v.contains("has notifications []"));
    }

    /** The point of the "unavailable" sections: Payment down makes money rules unknown, not the whole report fail. */
    @Test
    void withPaymentDown_itsRulesAreUnknown_andTheOthersStillRun() {
        fake.down("payment");

        Report report = consistency.check();

        assertThat(report.consistent()).isFalse();
        assertThat(report.rules()).extracting(Rule::id, Rule::status).containsExactly(
                org.assertj.core.groups.Tuple.tuple(1, Status.OK), org.assertj.core.groups.Tuple.tuple(2, Status.OK),
                org.assertj.core.groups.Tuple.tuple(3, Status.UNKNOWN), org.assertj.core.groups.Tuple.tuple(4, Status.UNKNOWN),
                org.assertj.core.groups.Tuple.tuple(5, Status.OK), org.assertj.core.groups.Tuple.tuple(6, Status.UNKNOWN));
        assertThat(report.warnings()).anyMatch(w -> w.startsWith("payment: payments unavailable (HTTP 503)"));
    }

    /** One order's trace: events in order, a redelivered event counted once with 2 copies, who handled each. */
    @Test
    void trace_showsEveryEventOfTheOrder_whoHandledIt_andRedeliveries() throws Exception {
        send(events.get("e2")); // a redelivery: same event, new offset
        awaitLogRows(events.size() + 1);

        Trace trace = traces.trace(o1).orElseThrow();

        assertThat(trace.order().data().status()).isEqualTo("CONFIRMED");
        assertThat(trace.events()).extracting(TraceEvent::eventType).containsExactly(EventTypes.ORDER_CREATED,
                EventTypes.STOCK_RESERVED, EventTypes.PAYMENT_SUCCEEDED, EventTypes.ORDER_CONFIRMED);
        TraceEvent reserved = trace.events().get(1);
        assertThat(reserved.copiesInKafka()).isEqualTo(2);
        assertThat(reserved.producer()).isEqualTo("inventory");
        assertThat(reserved.handledBy()).singleElement()
                .satisfies(h -> assertThat(h.service()).isEqualTo("payment"))
                .satisfies(h -> assertThat(h.status()).isEqualTo(Handling.HANDLED));
        TraceEvent confirmed = trace.events().get(3);
        assertThat(confirmed.handledBy()).extracting(TraceService.HandledBy::service)
                .containsExactly("inventory", "notification");
        assertThat(traces.trace(UUID.randomUUID().toString())).isEmpty();
    }

    /** A dead letter is stored with its reason, counted on the overview, and fails rule 4 until dealt with. */
    @Test
    void aDeadLetter_isStoredWithItsReason_andShowsOnTheOverview() throws Exception {
        ProducerRecord<String, String> dead = new ProducerRecord<>(Topics.ORDER_EVENTS + ".DLT", o1, "not json at all");
        dead.headers().add("kafka_dlt-original-topic", Topics.ORDER_EVENTS.getBytes(StandardCharsets.UTF_8));
        dead.headers().add("kafka_dlt-original-consumer-group", "inventory-service".getBytes(StandardCharsets.UTF_8));
        dead.headers().add("kafka_dlt-exception-fqcn", "tools.jackson.core.JacksonException".getBytes(StandardCharsets.UTF_8));
        dead.headers().add("kafka_dlt-exception-message", "Unrecognized token 'not'".getBytes(StandardCharsets.UTF_8));
        kafka.send(dead).get();
        long deadline = System.currentTimeMillis() + 30_000;
        while (jdbc.queryForObject("SELECT COUNT(*) FROM dead_letters", Long.class) == 0) {
            assertThat(System.currentTimeMillis()).as("dead letter stored").isLessThan(deadline);
            Thread.sleep(100);
        }

        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        mvc.perform(get("/admin/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deadLetters.data.total").value(1))
                .andExpect(jsonPath("$.deadLetters.data.latest[0].consumerGroup").value("inventory-service"))
                .andExpect(jsonPath("$.deadLetters.data.latest[0].exceptionMessage").value("Unrecognized token 'not'"))
                .andExpect(jsonPath("$.orders.data.summary.total").value(2))
                .andExpect(jsonPath("$.services[?(@.name == 'payment')].up").value(true));
        assertThat(consistency.check().rules().get(3).violations())
                .anyMatch(v -> v.contains("1 record(s) in the dead-letter topics"));
    }

    @Test
    void overview_keepsWorkingWithAServiceDown() throws Exception {
        fake.down("inventory");
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        mvc.perform(get("/admin/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.services[?(@.name == 'inventory')].up").value(false))
                .andExpect(jsonPath("$.stock.error").value("HTTP 503"))
                .andExpect(jsonPath("$.orders.data.summary.total").value(2));
    }

    // ---------------------------------------------------------------- helpers

    private void event(String name, String topic, String key, String type) {
        events.put(name, new Event(UUID.randomUUID().toString(), topic, key, type));
    }

    private void send(Event e) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", e.id());
        envelope.put("eventType", e.type());
        envelope.put("eventVersion", 1);
        envelope.put("orderId", e.key());
        envelope.put("correlationId", "corr-" + e.key().substring(0, 8));
        envelope.put("occurredAt", Instant.now().toString());
        envelope.put("payload", Map.of("customerId", "cust-alice"));
        ProducerRecord<String, String> record = new ProducerRecord<>(e.topic(), e.key(), json.writeValueAsString(envelope));
        record.headers().add(EventTypes.HEADER, e.type().getBytes(StandardCharsets.UTF_8));
        kafka.send(record).get();
    }

    private void awaitLogRows(long rows) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (jdbc.queryForObject("SELECT COUNT(*) FROM event_log", Long.class) < rows) {
            assertThat(System.currentTimeMillis()).as("event log has " + rows + " rows").isLessThan(deadline);
            Thread.sleep(100);
        }
    }

    private void put(String service, String path, Object body) {
        fake.put(service, path, json.writeValueAsString(body));
    }

    private Map<String, Object> order(String id, String status, String reason, String total, String product, int qty) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("orderId", id);
        o.put("customerId", "cust-alice");
        o.put("status", status);
        o.put("cancelReason", reason);
        o.put("totalAmount", total);
        o.put("currency", "INR");
        o.put("correlationId", "corr-" + id.substring(0, 8));
        o.put("createdAt", past.toString());
        o.put("updatedAt", past.toString());
        o.put("items", List.of(Map.of("productId", product, "productName", product, "unitPrice", "499.00",
                "quantity", qty)));
        return o;
    }

    private Map<String, Object> payment(String orderId, String status, String amount) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("orderId", orderId);
        p.put("customerId", "cust-alice");
        p.put("status", status);
        p.put("amount", amount);
        p.put("failureReason", null);
        p.put("updatedAt", past.toString());
        return p;
    }

    private Map<String, Object> notification(String orderId, String type, String event) {
        return Map.of("orderId", orderId, "customerId", "cust-alice", "type", type, "eventId", events.get(event).id(),
                "createdAt", past.toString());
    }

    private void outbox(String service, String... names) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String n : names) {
            Event e = events.get(n);
            rows.add(Map.of("eventId", e.id(), "topic", e.topic(), "messageKey", e.key(), "eventType", e.type(),
                    "createdAt", past.toString(), "publishedAt", past.toString()));
        }
        put(service, "/admin/outbox", Map.of("unpublished", 0, "truncated", false, "rows", rows));
    }

    private void processed(String service, String... names) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String n : names) {
            Event e = events.get(n);
            rows.add(Map.of("eventId", e.id(), "eventType", e.type(), "processedAt", past.toString(),
                    "duplicateCount", 0));
        }
        put(service, "/admin/processed", Map.of("truncated", false, "rows", rows));
    }
}
