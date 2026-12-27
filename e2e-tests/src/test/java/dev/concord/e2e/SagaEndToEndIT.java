package dev.concord.e2e;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M3 "done when": the happy path and both failure paths, end to end, through the real services and real Kafka.
 * Only the public HTTP APIs are used: POST/GET /orders (Order), GET /products and /reservations (Inventory),
 * GET /balances and /payments (Payment). Demo data comes from the services' db/seed scripts; each test uses a different
 * product, and checks differences (before vs after), so the tests don't depend on each other.
 */
class SagaEndToEndIT {

    private static final ConcordStack stack = new ConcordStack();
    private static final HttpClient http = HttpClient.newHttpClient();
    private static final ObjectMapper json = JsonMapper.builder().build();

    @BeforeAll
    static void startEverything() throws Exception {
        stack.start();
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

    // ---------------------------------------------------------------- helpers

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
