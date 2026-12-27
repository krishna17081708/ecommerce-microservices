package dev.concord.e2e;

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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M7 "done when": customer traffic goes through the gateway, and requests without a valid token are rejected. Every
 * request in this class goes to the gateway's port only, with real tokens from the real auth service; the services'
 * own ports are used by nothing here except the consistency checker (which reads databases, not APIs).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayIT {

    private static final ConcordStack stack = new ConcordStack();
    private static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final ObjectMapper json = JsonMapper.builder().build();
    private static final String DEMO_PASSWORD = "concord-demo-123";
    private static ConsistencyChecker checker;

    @BeforeAll
    static void startEverything() throws Exception {
        stack.start();
        checker = new ConsistencyChecker(stack);
    }

    @AfterAll
    static void stopEverything() {
        stack.close();
    }

    @AfterEach
    void consistencyRulesHold() throws Exception {
        System.out.println("[e2e] consistency OK: " + checker.assertConsistent());
    }

    /** The whole customer journey, through the gateway only: log in, browse, order, follow it, wallet, notifications. */
    @Test
    @Order(1)
    void customerJourney_throughTheGatewayOnly() throws Exception {
        String alice = logIn("alice@concord.test");
        assertThat(call("GET", "/api/products/cap-black", null, null).statusCode()).isEqualTo(200); // public
        BigDecimal before = body(call("GET", "/api/wallet", alice, null)).get("balance").decimalValue();

        HttpResponse<String> placed = call("POST", "/api/orders", alice,
                "{\"items\":[{\"productId\":\"cap-black\",\"quantity\":2}]}", "X-Correlation-Id", "m7-journey-1");
        assertThat(placed.statusCode()).isEqualTo(201);
        assertThat(placed.headers().firstValue("X-Correlation-Id")).hasValue("m7-journey-1");
        String orderId = body(placed).get("orderId").asString();

        JsonNode order = awaitFinal(alice, orderId);
        assertThat(order.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(storedColumn(orderId, "customer_id")).isEqualTo("cust-alice"); // from the token, not the client
        assertThat(body(call("GET", "/api/wallet", alice, null)).get("balance").decimalValue())
                .isEqualByComparingTo(before.subtract(new BigDecimal("998.00")));
        assertThat(body(call("GET", "/api/orders", alice, null)).get(0).get("orderId").asString()).isEqualTo(orderId);
        JsonNode notifications = awaitNotification(alice, orderId);
        assertThat(notifications.get("type").asString()).isEqualTo("ORDER_CONFIRMED");
        // the id given at the edge travelled through Order into the stored order (and from there into every event)
        assertThat(storedColumn(orderId, "correlation_id")).isEqualTo("m7-journey-1");
        System.out.println("[e2e] gateway journey: order " + orderId + " CONFIRMED, wallet -998.00, notification "
                + notifications.get("type").asString() + ", correlation id kept end to end");
    }

    /** "Done when", second half: no valid token → 401 on every protected route, and nothing happens behind it. */
    @Test
    @Order(2)
    void withoutAValidToken_everyProtectedRouteIs401_andNoOrderIsCreated() throws Exception {
        long ordersBefore = countOrders();
        String[][] protectedRoutes = {{"GET", "/api/orders"}, {"GET", "/api/orders/x"}, {"GET", "/api/wallet"},
                {"GET", "/api/notifications"}, {"POST", "/api/orders"}};
        String order = "{\"items\":[{\"productId\":\"mug-concord\",\"quantity\":1}]}";
        int checked = 0;
        for (String token : new String[]{null, "garbage", logIn("alice@concord.test") + "x"}) { // none, junk, broken sig
            for (String[] route : protectedRoutes) {
                HttpResponse<String> r = call(route[0], route[1], token, route[0].equals("POST") ? order : null,
                        "X-Customer-Id", "cust-alice");                 // a forged header doesn't help either
                assertThat(r.statusCode()).as(route[0] + " " + route[1] + " token=" + token).isEqualTo(401);
                checked++;
            }
        }
        assertThat(countOrders()).isEqualTo(ordersBefore);
        System.out.println("[e2e] gateway: " + checked + " requests without a valid token, all 401, 0 orders created");
    }

    /** Ownership: bob, with his own valid token and a forged header naming alice, still only ever sees bob. */
    @Test
    @Order(3)
    void usersSeeOnlyTheirOwnData_evenWithAForgedCustomerHeader() throws Exception {
        String alice = logIn("alice@concord.test");
        String bob = logIn("bob@concord.test");
        String aliceOrder = body(call("POST", "/api/orders", alice,
                "{\"items\":[{\"productId\":\"mug-concord\",\"quantity\":1}]}")).get("orderId").asString();
        awaitFinal(alice, aliceOrder);
        awaitNotification(alice, aliceOrder);

        assertThat(call("GET", "/api/orders/" + aliceOrder, bob, null, "X-Customer-Id", "cust-alice").statusCode())
                .isEqualTo(404);
        assertThat(body(call("GET", "/api/wallet", bob, null, "X-Customer-Id", "cust-alice")).get("customerId")
                .asString()).isEqualTo("cust-bob");
        JsonNode bobsOrders = body(call("GET", "/api/orders", bob, null, "X-Customer-Id", "cust-alice"));
        bobsOrders.forEach(o -> assertThat(o.get("orderId").asString()).isNotEqualTo(aliceOrder));
        JsonNode bobsNotifications = body(call("GET", "/api/notifications", bob, null, "X-Customer-Id", "cust-alice"));
        bobsNotifications.forEach(n -> assertThat(n.get("orderId").asString()).isNotEqualTo(aliceOrder));
        // internal views are not routed at all
        for (String path : new String[]{"/api/payments/" + aliceOrder, "/api/balances/cust-alice",
                "/api/reservations/" + aliceOrder}) {
            assertThat(call("GET", path, bob, null).statusCode()).as(path).isEqualTo(404);
        }
    }

    /**
     * M8.5: a brand-new account gets its own wallet. Sign-up publishes UserRegistered through Auth's outbox; Payment
     * opens the wallet with the welcome balance (it arrives a moment later: eventual consistency), and the first
     * order is paid from it. Until M8.5 this order was cancelled with PAYMENT_FAILED / UNKNOWN_CUSTOMER.
     */
    @Test
    @Order(4)
    void newAccount_getsAWelcomeWallet_andItsFirstOrderIsConfirmed() throws Exception {
        String email = "new-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        long signedUpAt = System.currentTimeMillis();
        assertThat(call("POST", "/api/auth/signup", null,
                "{\"email\":\"" + email + "\",\"password\":\"long-enough-1\"}").statusCode()).isEqualTo(201);
        String token = logIn(email, "long-enough-1");
        assertThat(body(call("GET", "/api/orders", token, null)).size()).isZero();

        JsonNode wallet = awaitWallet(token);
        long walletAfterMs = System.currentTimeMillis() - signedUpAt;
        assertThat(wallet.get("balance").decimalValue()).isEqualByComparingTo(ConsistencyChecker.WELCOME_BALANCE);

        String orderId = body(call("POST", "/api/orders", token,
                "{\"items\":[{\"productId\":\"mug-concord\",\"quantity\":1}]}")).get("orderId").asString();
        JsonNode order = awaitFinal(token, orderId);
        assertThat(order.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(body(call("GET", "/api/wallet", token, null)).get("balance").decimalValue())
                .isEqualByComparingTo(ConsistencyChecker.WELCOME_BALANCE.subtract(new BigDecimal("349.00")));
        awaitNotification(token, orderId);
        System.out.println("[e2e] new account: wallet " + wallet.get("balance").asString() + " visible "
                + walletAfterMs + " ms after sign-up; first order CONFIRMED, wallet -349.00");
    }

    /** The gateway keeps a burst per user: 100 requests at once from one token → some 429, none reach a service. */
    @Test
    @Order(5)
    void aBurstFromOneUser_isRateLimited() throws Exception {
        String broke = logIn("broke@concord.test");
        List<java.util.concurrent.CompletableFuture<HttpResponse<String>>> burst = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            burst.add(http.sendAsync(request("GET", "/api/orders", broke, null), HttpResponse.BodyHandlers.ofString()));
        }
        int ok = 0;
        int limited = 0;
        for (var f : burst) {
            int status = f.get().statusCode();
            ok += status == 200 ? 1 : 0;
            limited += status == 429 ? 1 : 0;
        }
        assertThat(ok + limited).isEqualTo(100);
        assertThat(limited).isPositive();
        assertThat(ok).isGreaterThanOrEqualTo(40);                       // at least the burst capacity got through
        Thread.sleep(1_500);
        assertThat(call("GET", "/api/orders", broke, null).statusCode()).isEqualTo(200); // refilled
        System.out.println("[e2e] gateway rate limit: 100 concurrent requests from one user -> " + ok + " x 200, "
                + limited + " x 429");
    }

    /**
     * Auth is needed to log in, not to use a token: the gateway verifies tokens with the public key it has already
     * fetched. With auth killed, an existing token still works; logging in doesn't.
     */
    @Test
    @Order(6)
    void authDown_existingTokensStillWork_butNobodyCanLogIn() throws Exception {
        String alice = logIn("alice@concord.test");
        assertThat(call("GET", "/api/wallet", alice, null).statusCode()).isEqualTo(200);
        stack.kill("auth-service");
        try {
            assertThat(call("GET", "/api/wallet", alice, null).statusCode()).isEqualTo(200);
            int login = call("POST", "/api/auth/login", null,
                    "{\"email\":\"alice@concord.test\",\"password\":\"" + DEMO_PASSWORD + "\"}").statusCode();
            assertThat(login).isGreaterThanOrEqualTo(500);
            System.out.println("[e2e] auth down: existing token -> 200, log-in -> " + login);
        } finally {
            stack.restart("auth-service", stack.authPort);
        }
    }

    /**
     * M8.5: the customer cancels while the order is still PENDING. Payment is stopped so the order cannot finish
     * first (normally PENDING lasts about a second). The cancel reuses OrderCancelled: Inventory releases the stock
     * at once, and Payment, once back, either refunds or never charges. Either way the wallet ends where it began.
     */
    @Test
    @Order(7)
    void cancelWhilePending_releasesStock_andTheWalletEndsUnchanged() throws Exception {
        String alice = logIn("alice@concord.test");
        String bob = logIn("bob@concord.test");
        BigDecimal walletBefore = body(call("GET", "/api/wallet", alice, null)).get("balance").decimalValue();
        int stockBefore = body(call("GET", "/api/products/mug-concord", null, null)).get("available").asInt();

        stack.kill("payment-service");
        String orderId;
        try {
            orderId = body(call("POST", "/api/orders", alice,
                    "{\"items\":[{\"productId\":\"mug-concord\",\"quantity\":2}]}")).get("orderId").asString();
            awaitStock(stockBefore - 2); // Inventory reserved it; the order waits for a payment that can't happen

            assertThat(call("POST", "/api/orders/" + orderId + "/cancel", bob, null).statusCode())
                    .as("someone else's order").isEqualTo(404);
            HttpResponse<String> cancelled = call("POST", "/api/orders/" + orderId + "/cancel", alice, null);
            JsonNode order = body(cancelled);
            assertThat(order.get("status").asString()).isEqualTo("CANCELLED");
            assertThat(order.get("cancelReason").asString()).isEqualTo("CANCELLED_BY_CUSTOMER");
            assertThat(call("POST", "/api/orders/" + orderId + "/cancel", alice, null).statusCode())
                    .as("a repeated click").isEqualTo(200);
            awaitStock(stockBefore); // released while Payment is still down
        } finally {
            stack.restart("payment-service", stack.paymentPort);
        }

        checker.assertConsistent(); // waits until Payment has caught up on everything it missed
        assertThat(body(call("GET", "/api/wallet", alice, null)).get("balance").decimalValue())
                .isEqualByComparingTo(walletBefore);
        String payment = paymentStatus(orderId);
        assertThat(payment).isIn("CANCELLED_BEFORE_CHARGE", "REFUNDED");
        assertThat(awaitNotification(alice, orderId).get("type").asString()).isEqualTo("ORDER_CANCELLED");
        System.out.println("[e2e] cancel while pending: order " + orderId + " CANCELLED_BY_CUSTOMER, stock back to "
                + stockBefore + ", payment " + payment + ", wallet unchanged at " + walletBefore);
    }

    /** Once the saga has finished, cancelling is refused with 409 and changes nothing. */
    @Test
    @Order(8)
    void cancellingAConfirmedOrder_is409() throws Exception {
        String alice = logIn("alice@concord.test");
        String orderId = body(call("POST", "/api/orders", alice,
                "{\"items\":[{\"productId\":\"cap-black\",\"quantity\":1}]}")).get("orderId").asString();
        assertThat(awaitFinal(alice, orderId).get("status").asString()).isEqualTo("CONFIRMED");
        awaitNotification(alice, orderId);

        HttpResponse<String> r = call("POST", "/api/orders/" + orderId + "/cancel", alice, null);
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(json.readTree(r.body()).get("orderStatus").asString()).isEqualTo("CONFIRMED");
        assertThat(body(call("GET", "/api/orders/" + orderId, alice, null)).get("status").asString())
                .isEqualTo("CONFIRMED");
    }

    // ---------------------------------------------------------------- helpers

    private static JsonNode awaitWallet(String token) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            HttpResponse<String> r = call("GET", "/api/wallet", token, null);
            if (r.statusCode() == 200) {
                return json.readTree(r.body());
            }
            assertThat(r.statusCode()).as("wallet not there yet").isEqualTo(404);
            assertThat(System.currentTimeMillis()).as("wallet opened").isLessThan(deadline);
            Thread.sleep(100);
        }
    }

    private static void awaitStock(int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (body(call("GET", "/api/products/mug-concord", null, null)).get("available").asInt() != expected) {
            assertThat(System.currentTimeMillis()).as("mug stock reaches " + expected).isLessThan(deadline);
            Thread.sleep(200);
        }
    }

    private static String paymentStatus(String orderId) throws Exception {
        try (Connection c = stack.rootConnection();
             PreparedStatement st = c.prepareStatement("SELECT status FROM payment_db.payments WHERE order_id = ?")) {
            st.setString(1, orderId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String logIn(String email) throws Exception {
        return logIn(email, DEMO_PASSWORD);
    }

    private static String logIn(String email, String password) throws Exception {
        HttpResponse<String> r = call("POST", "/api/auth/login", null,
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return body(r).get("accessToken").asString();
    }

    private static JsonNode awaitFinal(String token, String orderId) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (true) {
            JsonNode order = body(call("GET", "/api/orders/" + orderId, token, null));
            if (!order.get("status").asString().equals("PENDING")) {
                return order;
            }
            assertThat(System.currentTimeMillis()).as("order " + orderId + " final").isLessThan(deadline);
            Thread.sleep(250);
        }
    }

    private static JsonNode awaitNotification(String token, String orderId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            for (JsonNode n : body(call("GET", "/api/notifications", token, null))) {
                if (n.get("orderId").asString().equals(orderId)) {
                    return n;
                }
            }
            assertThat(System.currentTimeMillis()).as("notification for " + orderId).isLessThan(deadline);
            Thread.sleep(250);
        }
    }

    private static HttpResponse<String> call(String method, String path, String token, String body,
                                             String... headers) throws Exception {
        return http.send(request(method, path, token, body, headers), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest request(String method, String path, String token, String body, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + stack.gatewayPort + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return b.build();
    }

    private static JsonNode body(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.uri() + " " + response.body()).isBetween(200, 299);
        return json.readTree(response.body());
    }

    private static long countOrders() throws Exception {
        try (Connection c = stack.rootConnection();
             ResultSet rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM order_db.orders")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String storedColumn(String orderId, String column) throws Exception {
        try (Connection c = stack.rootConnection();
             PreparedStatement st = c.prepareStatement("SELECT " + column + " FROM order_db.orders WHERE id = ?")) {
            st.setString(1, orderId);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }
}
