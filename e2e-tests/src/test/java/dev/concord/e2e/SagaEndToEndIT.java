package dev.concord.e2e;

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

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M3 "done when": the happy path and both failure paths, end to end, through the real services and real Kafka.
 * Only the public HTTP APIs are used: POST/GET /orders (Order), GET /products and /reservations (Inventory),
 * GET /balances and /payments (Payment). Demo data comes from the services' db/seed scripts; each test uses a different
 * product, and checks differences (before vs after), so the tests don't depend on each other. The replay test runs
 * last because it replays everything the other tests produced.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SagaEndToEndIT {

    private static final ConcordStack stack = new ConcordStack();
    private static final HttpClient http = HttpClient.newHttpClient();
    private static final ObjectMapper json = JsonMapper.builder().build();
    private static ConsistencyChecker checker;

    @BeforeAll
    static void startEverything() throws Exception {
        stack.start();
        checker = new ConsistencyChecker(stack);
    }

    /** M5: the consistency rules of design §7 must hold after every end-to-end test, the replay included. */
    @AfterEach
    void consistencyRulesHold() throws Exception {
        System.out.println("[e2e] consistency OK: " + checker.assertConsistent());
    }

    @AfterAll
    static void stopEverything() {
        stack.close();
    }

    @Test
    void happyPath_orderConfirmed_stockCommitted_customerCharged() throws Exception {
        int stockBefore = stock("cap-black");
        BigDecimal balanceBefore = balance("cust-alice");

        String orderId = placeOrder("cust-alice", "cap-black", 2);
        JsonNode order = awaitOrder("cust-alice", orderId, o -> !o.get("status").asString().equals("PENDING"));

        assertThat(order.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(stock("cap-black")).isEqualTo(stockBefore - 2);
        assertThat(awaitReservationStatus(orderId, "COMMITTED")).isEqualTo("COMMITTED");
        JsonNode payment = get(stack.paymentPort, "/payments/" + orderId);
        assertThat(payment.get("status").asString()).isEqualTo("CHARGED");
        assertThat(payment.get("amount").decimalValue()).isEqualByComparingTo("998.00"); // 2 x 499.00
        assertThat(balance("cust-alice")).isEqualByComparingTo(balanceBefore.subtract(new BigDecimal("998.00")));
    }

    @Test
    void outOfStock_orderCancelled_nothingTakenNothingCharged() throws Exception {
        int stockBefore = stock("tshirt-blue");
        BigDecimal balanceBefore = balance("cust-alice");

        String orderId = placeOrder("cust-alice", "tshirt-blue", stockBefore + 1);
        JsonNode order = awaitOrder("cust-alice", orderId, o -> !o.get("status").asString().equals("PENDING"));

        assertThat(order.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(order.get("cancelReason").asString()).isEqualTo("OUT_OF_STOCK");
        assertThat(stock("tshirt-blue")).isEqualTo(stockBefore);
        assertThat(get(stack.inventoryPort, "/reservations/" + orderId).get("status").asString()).isEqualTo("REJECTED");
        // Payment only sees OrderCancelled. It can't tell "stock was rejected" from "the cancel overtook StockReserved",
        // so it stores the cancellation marker: nothing charged, and nothing ever will be.
        assertThat(awaitPaymentStatus(orderId, "CANCELLED_BEFORE_CHARGE")).isEqualTo("CANCELLED_BEFORE_CHARGE");
        assertThat(balance("cust-alice")).isEqualByComparingTo(balanceBefore);
    }

    @Test
    void paymentFailed_orderCancelled_andTheReservedStockIsReleased() throws Exception {
        int stockBefore = stock("hoodie-grey");

        String orderId = placeOrder("cust-broke", "hoodie-grey", 1);
        JsonNode order = awaitOrder("cust-broke", orderId, o -> !o.get("status").asString().equals("PENDING"));

        assertThat(order.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(order.get("cancelReason").asString()).isEqualTo("PAYMENT_FAILED");
        JsonNode payment = get(stack.paymentPort, "/payments/" + orderId);
        assertThat(payment.get("status").asString()).isEqualTo("FAILED");
        assertThat(payment.get("failureReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        // compensation: OrderCancelled → Inventory gives the hoodie back
        assertThat(awaitReservationStatus(orderId, "RELEASED")).isEqualTo("RELEASED");
        assertThat(stock("hoodie-grey")).isEqualTo(stockBefore);
        assertThat(balance("cust-broke")).isEqualByComparingTo("0.00");
    }

    @Test
    void unknownCustomer_isAPaymentFailure_too() throws Exception {
        String orderId = placeOrder("cust-nobody", "mug-concord", 1);
        JsonNode order = awaitOrder("cust-nobody", orderId, o -> !o.get("status").asString().equals("PENDING"));

        assertThat(order.get("cancelReason").asString()).isEqualTo("PAYMENT_FAILED");
        assertThat(get(stack.paymentPort, "/payments/" + orderId).get("failureReason").asString())
                .isEqualTo("UNKNOWN_CUSTOMER");
        assertThat(awaitReservationStatus(orderId, "RELEASED")).isEqualTo("RELEASED");
    }

    /**
     * Flash sale through the whole saga: more orders than units, placed at once. Checks the design's consistency
     * rules (section 7): every order final; stock taken = units in confirmed orders; money charged = confirmed totals.
     */
    @Test
    void flashSale_8OrdersFor5Sneakers_exactly5Confirmed_stockAndMoneyReconcile() throws Exception {
        int stockBefore = stock("sneakers-flash");
        BigDecimal balanceBefore = balance("cust-alice");
        int orders = stockBefore + 3;

        ExecutorService pool = Executors.newFixedThreadPool(orders);
        List<CompletableFuture<String>> placed = new ArrayList<>();
        for (int i = 0; i < orders; i++) {
            placed.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return placeOrder("cust-alice", "sneakers-flash", 1);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, pool));
        }
        List<String> statuses = new ArrayList<>();
        for (CompletableFuture<String> f : placed) {
            String orderId = f.get();
            statuses.add(awaitOrder("cust-alice", orderId,
                    o -> !o.get("status").asString().equals("PENDING")).get("status").asString());
        }
        pool.shutdown();

        assertThat(statuses).filteredOn("CONFIRMED"::equals).hasSize(stockBefore);
        assertThat(statuses).filteredOn("CANCELLED"::equals).hasSize(3);
        assertThat(stock("sneakers-flash")).isZero();
        assertThat(balance("cust-alice")).isEqualByComparingTo(
                balanceBefore.subtract(new BigDecimal("2499.00").multiply(BigDecimal.valueOf(stockBefore))));
    }

    /**
     * M4, decision D3, with a real outage: Payment is killed, an order is placed, Inventory reserves the stock, and
     * nobody answers. After the timeout Order cancels it (TIMEOUT) and Inventory gives the stock back. When Payment
     * comes back it finds StockReserved and OrderCancelled waiting, in either order: it either charges and then
     * refunds, or sees the cancel first and never charges. Either way the customer ends with their money.
     */
    @Test
    void paymentDown_orderTimesOut_stockReleased_andMoneyIsWholeWhenPaymentReturns() throws Exception {
        int stockBefore = stock("mug-concord");
        BigDecimal balanceBefore = balance("cust-alice");
        stack.kill("payment-service");
        try {
            String orderId = placeOrder("cust-alice", "mug-concord", 1);
            JsonNode order = awaitOrder("cust-alice", orderId, o -> !o.get("status").asString().equals("PENDING"));

            assertThat(order.get("status").asString()).isEqualTo("CANCELLED");
            assertThat(order.get("cancelReason").asString()).isEqualTo("TIMEOUT");
            assertThat(awaitReservationStatus(orderId, "RELEASED")).isEqualTo("RELEASED");
            assertThat(stock("mug-concord")).isEqualTo(stockBefore);

            stack.restart("payment-service", stack.paymentPort);
            String paymentStatus = awaitPaymentStatusIn(orderId, List.of("REFUNDED", "CANCELLED_BEFORE_CHARGE"));
            assertThat(paymentStatus).isIn("REFUNDED", "CANCELLED_BEFORE_CHARGE");
            assertThat(balance("cust-alice")).isEqualByComparingTo(balanceBefore);
            System.out.println("[e2e] timeout test: Payment ended with " + paymentStatus);
        } finally {
            if (status(stack.paymentPort, "/actuator/health") != 200) {
                stack.restart("payment-service", stack.paymentPort);
            }
        }
    }

    /**
     * M4 "done when": replaying every event twice changes nothing. All records of all three topics (from every test
     * in this class) are sent again, twice, exactly as they were. Afterwards the whole business state (every order,
     * product, reservation, balance, payment, notification (M6), and the number of events each service has emitted)
     * must be identical,
     * and each service must have counted exactly two duplicates for every event it handles.
     */
    @Test
    @Order(Integer.MAX_VALUE)
    void replayingEveryEventTwice_changesNothing() throws Exception {
        // make sure there is something of every kind to replay, even when this test runs alone
        awaitOrder("cust-alice", placeOrder("cust-alice", "cap-black", 1), o -> isFinal(o));
        awaitOrder("cust-broke", placeOrder("cust-broke", "cap-black", 1), o -> isFinal(o));
        awaitOrder("cust-alice", placeOrder("cust-alice", "cap-black", 99), o -> isFinal(o));

        EventReplay replay = new EventReplay(stack);
        replay.awaitQuiet();
        Map<String, List<String>> before = replay.snapshot();
        Map<String, Long> duplicatesBefore = duplicateCounts(replay);
        List<ConsumerRecord<String, String>> everything = replay.readEverything();

        replay.resend(everything);
        replay.resend(everything);
        replay.awaitQuiet();

        assertThat(replay.snapshot()).isEqualTo(before);
        for (String db : EventReplay.HANDLED.keySet()) {
            long handled = everything.stream()
                    .filter(r -> EventReplay.HANDLED.get(db).contains(EventReplay.eventType(r))).count();
            assertThat(replay.duplicateCount(db) - duplicatesBefore.get(db)).as(db).isEqualTo(2 * handled);
        }
        System.out.println("[e2e] replayed " + everything.size() + " records twice; state unchanged; "
                + before.get("orders").size() + " orders and " + before.get("notifications").size()
                + " notifications compared");
    }

    // ---------------------------------------------------------------- helpers

    private static boolean isFinal(JsonNode order) {
        return !order.get("status").asString().equals("PENDING");
    }

    private static Map<String, Long> duplicateCounts(EventReplay replay) throws Exception {
        Map<String, Long> counts = new java.util.HashMap<>();
        for (String db : EventReplay.HANDLED.keySet()) {
            counts.put(db, replay.duplicateCount(db));
        }
        return counts;
    }

    private static String awaitPaymentStatusIn(String orderId, List<String> expected) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        String status = "missing";
        while (System.currentTimeMillis() < deadline) {
            if (status(stack.paymentPort, "/payments/" + orderId) == 200) {
                status = get(stack.paymentPort, "/payments/" + orderId).get("status").asString();
                if (expected.contains(status)) {
                    return status;
                }
            }
            Thread.sleep(250);
        }
        return status;
    }

    private static String placeOrder(String customer, String productId, int quantity) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + stack.orderPort + "/orders"))
                .header("Content-Type", "application/json")
                .header("X-Customer-Id", customer)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":" + quantity + "}]}"))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body()).get("orderId").asString();
    }

    private static JsonNode awaitOrder(String customer, String orderId, Predicate<JsonNode> done) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (true) {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://localhost:" + stack.orderPort + "/orders/" + orderId))
                    .header("X-Customer-Id", customer).build();
            JsonNode order = json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
            if (done.test(order)) {
                return order;
            }
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Order " + orderId + " still " + order.get("status") + " after 60 s");
            }
            Thread.sleep(250);
        }
    }

    /** Inventory reacts to OrderConfirmed/OrderCancelled a moment after Order changes (decision D6's cost). */
    private static String awaitReservationStatus(String orderId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        String status;
        do {
            status = get(stack.inventoryPort, "/reservations/" + orderId).get("status").asString();
            if (status.equals(expected)) {
                return status;
            }
            Thread.sleep(250);
        } while (System.currentTimeMillis() < deadline);
        return status;
    }

    private static String awaitPaymentStatus(String orderId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        String status = "missing";
        do {
            if (status(stack.paymentPort, "/payments/" + orderId) == 200) {
                status = get(stack.paymentPort, "/payments/" + orderId).get("status").asString();
                if (status.equals(expected)) {
                    return status;
                }
            }
            Thread.sleep(250);
        } while (System.currentTimeMillis() < deadline);
        return status;
    }

    private static int stock(String productId) throws Exception {
        return get(stack.inventoryPort, "/products/" + productId).get("available").asInt();
    }

    private static BigDecimal balance(String customer) throws Exception {
        return get(stack.paymentPort, "/balances/" + customer).get("balance").decimalValue();
    }

    private static JsonNode get(int port, String path) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + " → " + response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private static int status(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
