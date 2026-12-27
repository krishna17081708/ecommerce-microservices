package dev.concord.e2e;

import dev.concord.events.EventTypes;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M5 proof tests: crashes in the middle of a flow, a crash between "saved" and "published", and a flash sale, each
 * followed by the {@link ConsistencyChecker} (design §7). The stack is fresh for this class, so the checker's baseline
 * is the seed data. Each test prints one "[e2e]" line with what actually happened in that run.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProofIT {

    private static final ConcordStack stack = new ConcordStack();
    private static final ConcordClient client = new ConcordClient(stack);
    private static final ObjectMapper json = JsonMapper.builder().build();
    private static ConsistencyChecker checker;

    /** Generous: a restarted consumer may first wait for Kafka to drop its dead predecessor from the group. */
    private static final Duration FINAL_WITHIN = Duration.ofSeconds(150);
    /** Mixed customers so crashes hit every path: alice pays, bob runs out of money, broke always fails payment. */
    private static final String[] CUSTOMERS = {"cust-alice", "cust-alice", "cust-bob", "cust-broke"};
    private static final String[] PRODUCTS = {"mug-concord", "tshirt-blue", "cap-black"};

    @BeforeAll
    static void startEverything() throws Exception {
        stack.start();
        checker = new ConsistencyChecker(stack);
    }

    @AfterAll
    static void stopEverything() {
        stack.close();
    }

    /** Design §7, after every proof test. */
    @AfterEach
    void consistencyRulesHold() throws Exception {
        System.out.println("[e2e] consistency OK: " + checker.assertConsistent());
    }

    /** M orders, small stock, all at once (a start gate releases every thread together), through the whole saga. */
    @Test
    @Order(1)
    void flashSale_40OrdersFor5Sneakers_exactly5Confirmed_restOutOfStock() throws Exception {
        int stockBefore = client.stock("sneakers-flash");
        int orders = 40;
        ExecutorService pool = Executors.newFixedThreadPool(orders);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> placed = new ArrayList<>();
        for (int i = 0; i < orders; i++) {
            placed.add(pool.submit(() -> {
                go.await();
                return client.placeOrder("cust-alice", "sneakers-flash", 1);
            }));
        }
        go.countDown();
        List<String> outcomes = new ArrayList<>();
        for (Future<String> f : placed) {
            JsonNode order = client.awaitFinal("cust-alice", f.get(), FINAL_WITHIN);
            outcomes.add(outcome(order));
        }
        pool.shutdown();

        assertThat(outcomes).filteredOn("CONFIRMED"::equals).hasSize(stockBefore);
        assertThat(outcomes).filteredOn("CANCELLED/OUT_OF_STOCK"::equals).hasSize(orders - stockBefore);
        assertThat(client.stock("sneakers-flash")).isZero();
        System.out.println("[e2e] flash sale: " + orders + " orders for " + stockBefore + " units -> " + count(outcomes));
    }

    /**
     * The outbox's promise at the system level: an order whose OrderCreated row is committed, but whose service dies
     * before publishing it, still produces exactly one OrderCreated (the same eventId) after a restart. To make "dies
     * before publishing" certain instead of lucky, Order runs with its outbox poller switched off while the orders
     * are placed, then is killed (no graceful shutdown) and restarted normally.
     */
    @Test
    @Order(2)
    void outboxCrash_savedButNeverPublished_isPublishedExactlyOnceAfterRestart() throws Exception {
        stack.kill("order-service");
        stack.restartWith("order-service", stack.orderPort, "--concord.outbox.scheduler-enabled=false");
        List<String> orderIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            orderIds.add(client.placeOrder("cust-alice", "mug-concord", 1));
        }
        Map<String, String> savedEventIds = new HashMap<>();
        for (List<String> r : rows("SELECT message_key, event_id FROM order_db.outbox "
                + "WHERE event_type = 'OrderCreated' AND published_at IS NULL")) {
            savedEventIds.put(r.get(0), r.get(1));
        }
        assertThat(savedEventIds).containsOnlyKeys(orderIds);              // saved, not published
        assertThat(orderCreatedInKafka(orderIds)).isEmpty();                // really not in Kafka

        stack.kill("order-service");                                        // the crash
        stack.restart("order-service", stack.orderPort);

        List<String> outcomes = new ArrayList<>();
        for (String id : orderIds) {
            outcomes.add(outcome(client.awaitFinal("cust-alice", id, FINAL_WITHIN)));
        }
        Map<String, List<String>> inKafka = orderCreatedInKafka(orderIds);
        for (String id : orderIds) {
            // copies of the same eventId would be allowed (at-least-once; the inboxes drop them): a second
            // *different* OrderCreated for the same order would not
            assertThat(Set.copyOf(inKafka.get(id))).as(id).containsExactly(savedEventIds.get(id));
        }
        long copies = inKafka.values().stream().mapToLong(List::size).sum();
        System.out.println("[e2e] outbox crash: " + orderIds.size() + " OrderCreated saved, 0 in Kafka at the crash; "
                + "after restart " + copies + " records, " + inKafka.size() + " distinct orders, outcomes " + count(outcomes));
    }

    @Test
    @Order(3)
    void paymentCrashesDuringOrders_everyOrderEndsFinal() throws Exception {
        crashDuringOrders("payment-service", stack.paymentPort, "payment_db.payments", 3);
    }

    @Test
    @Order(4)
    void inventoryCrashesDuringOrders_everyOrderEndsFinal() throws Exception {
        crashDuringOrders("inventory-service", stack.inventoryPort, "inventory_db.reservations", 3);
    }

    @Test
    @Order(5)
    void orderCrashesDuringOrders_everyOrderEndsFinal() throws Exception {
        crashDuringOrders("order-service", stack.orderPort, "order_db.orders", 8);
    }

    /** M6: Notification is a leaf (nobody waits for it), so orders finish anyway; the checker's rule 5 then proves
     *  that every final order still got exactly one notification, with redeliveries after the crash dropped. */
    @Test
    @Order(6)
    void notificationCrashesDuringOrders_everyFinalOrderGetsExactlyOneNotification() throws Exception {
        crashDuringOrders("notification-service", stack.notificationPort, "notification_db.notifications", 3);
    }

    /**
     * Tests the test: a checker that never fails proves nothing. Each rule is broken by hand in the database, the
     * checker must report it, and the damage is undone. (Rule 1 can't be faked this way: a PENDING order is
     * cancelled by the timeout checker within seconds, which is the point of rule 1.)
     */
    @Test
    @Order(Integer.MAX_VALUE)
    void checkerReportsBrokenRules() throws Exception {
        assertThat(checker.violations()).isEmpty();

        exec("UPDATE inventory_db.products SET available = available + 1 WHERE id = 'mug-concord'");
        try {
            assertThat(checker.violations()).anyMatch(v -> v.startsWith("rule 2: mug-concord"));
        } finally {
            exec("UPDATE inventory_db.products SET available = available - 1 WHERE id = 'mug-concord'");
        }

        exec("UPDATE payment_db.customer_balances SET balance = balance - 1 WHERE customer_id = 'cust-alice'");
        try {
            assertThat(checker.violations()).anyMatch(v -> v.startsWith("rule 3: cust-alice lost"));
        } finally {
            exec("UPDATE payment_db.customer_balances SET balance = balance + 1 WHERE customer_id = 'cust-alice'");
        }

        String notified = rows("SELECT order_id FROM notification_db.notifications LIMIT 1").getFirst().getFirst();
        exec("CREATE TABLE notification_db.notifications_backup AS SELECT * FROM notification_db.notifications "
                + "WHERE order_id = '" + notified + "'");
        exec("DELETE FROM notification_db.notifications WHERE order_id = '" + notified + "'");
        try {
            assertThat(checker.violations()).anyMatch(v -> v.startsWith("rule 5: order " + notified));
        } finally {
            exec("INSERT INTO notification_db.notifications SELECT * FROM notification_db.notifications_backup");
            exec("DROP TABLE notification_db.notifications_backup");
        }

        String eventId = rows("SELECT event_id FROM payment_db.processed_events LIMIT 1").getFirst().getFirst();
        exec("CREATE TABLE payment_db.processed_backup AS SELECT * FROM payment_db.processed_events "
                + "WHERE event_id = '" + eventId + "'");
        exec("DELETE FROM payment_db.processed_events WHERE event_id = '" + eventId + "'");
        try {
            assertThat(checker.violations()).anyMatch(v -> v.startsWith("rule 4: payment_db never processed")
                    && v.contains(eventId));
        } finally {
            exec("INSERT INTO payment_db.processed_events SELECT * FROM payment_db.processed_backup");
            exec("DROP TABLE payment_db.processed_backup");
        }
        System.out.println("[e2e] checker reported each hand-made break "
                + "(stock +1, balance -1, notification deleted, inbox row deleted)");
    }

    // ---------------------------------------------------------------- the crash harness

    /**
     * Places 30 one-unit orders, one every 50 ms from a small thread pool; as soon as {@code killAfter} new rows have
     * appeared in {@code progressTable} (so the service is busy with this batch), kills {@code service} with
     * destroyForcibly: no graceful shutdown, no transaction finished, no offset committed. Orders keep being placed
     * while it is down (those Order can't accept are counted as rejected). After 2 s it is restarted, and every
     * accepted order must end CONFIRMED or CANCELLED; the consistency checker then runs (@AfterEach).
     */
    private void crashDuringOrders(String service, int port, String progressTable, int killAfter) throws Exception {
        int orders = 30;
        long baseline = countRows(progressTable);
        List<String[]> accepted = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CompletableFuture<Void> placing = CompletableFuture.runAsync(() -> {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < orders; i++) {
                String customer = CUSTOMERS[i % CUSTOMERS.length];
                String product = PRODUCTS[i % PRODUCTS.length];
                tasks.add(pool.submit(() -> client.tryPlaceOrder(customer, product, 1).ifPresentOrElse(
                        id -> accepted.add(new String[]{customer, id}), rejected::incrementAndGet)));
                sleep(50);
            }
            tasks.forEach(ProofIT::join);
        });

        long deadline = System.currentTimeMillis() + 30_000;
        while (countRows(progressTable) - baseline < killAfter) {
            assertThat(System.currentTimeMillis()).as("progress before the kill").isLessThan(deadline);
            Thread.sleep(20);
        }
        stack.kill(service);
        long progressAtKill = countRows(progressTable) - baseline;
        long pendingAtKill = countRows("order_db.orders WHERE status = 'PENDING'");
        long unpublishedAtKill = countRows("order_db.outbox WHERE published_at IS NULL");

        placing.get();
        pool.shutdown();
        Thread.sleep(2_000);
        long restartStarted = System.currentTimeMillis();
        stack.restart(service, port);
        long restartMillis = System.currentTimeMillis() - restartStarted;

        List<String> outcomes = new ArrayList<>();
        for (String[] order : accepted) {
            outcomes.add(outcome(client.awaitFinal(order[0], order[1], FINAL_WITHIN)));
        }
        // a crash after the batch had finished would prove nothing
        assertThat(pendingAtKill).as("orders in flight when " + service + " was killed").isPositive();
        System.out.println("[e2e] crash " + service + ": killed after " + progressAtKill + " new rows in "
                + progressTable + "; at the kill " + pendingAtKill + " orders PENDING, " + unpublishedAtKill
                + " unpublished Order outbox rows; accepted " + accepted.size() + ", rejected " + rejected.get()
                + "; restart took " + restartMillis + " ms; outcomes " + count(outcomes));
    }

    // ---------------------------------------------------------------- helpers

    private static String outcome(JsonNode order) {
        String status = order.get("status").asString();
        JsonNode reason = order.get("cancelReason");
        return reason == null || reason.isNull() ? status : status + "/" + reason.asString();
    }

    private static Map<String, Long> count(List<String> outcomes) {
        return outcomes.stream().collect(Collectors.groupingBy(o -> o, TreeMap::new, Collectors.counting()));
    }

    /** eventIds of every OrderCreated record in Kafka for these orders, one entry per record (copies included). */
    private static Map<String, List<String>> orderCreatedInKafka(List<String> orderIds) {
        Map<String, List<String>> found = new HashMap<>();
        for (ConsumerRecord<String, String> r : new EventReplay(stack).readEverything()) {
            if (EventTypes.ORDER_CREATED.equals(EventReplay.eventType(r)) && orderIds.contains(r.key())) {
                found.computeIfAbsent(r.key(), k -> new ArrayList<>())
                        .add(json.readTree(r.value()).get("eventId").asString());
            }
        }
        return found;
    }

    private static long countRows(String tableAndWhere) throws Exception {
        return Long.parseLong(rows("SELECT COUNT(*) FROM " + tableAndWhere).getFirst().getFirst());
    }

    private static List<List<String>> rows(String sql) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        try (Connection c = stack.rootConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = stack.rootConnection(); Statement st = c.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Future<?> task) {
        try {
            task.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
