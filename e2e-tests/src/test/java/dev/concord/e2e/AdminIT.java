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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M9 "done when": the crash test can be shown live, and the dashboard shows the orders recovering. Every request
 * goes through the gateway with real tokens, exactly as the dashboard's browser does. The M5 checker (which reads the
 * databases) still runs after each test, so the dashboard's own report is compared against an independent one.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdminIT {

    /**
     * A 90 s order timeout (instead of the e2e default of 15 s), so the orders waiting on the crashed Payment are
     * finished by Payment after its restart, not cancelled by the timeout first: that recovery is what is shown.
     */
    private static final ConcordStack stack = new ConcordStack(Duration.ofSeconds(90));
    private static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final ObjectMapper json = JsonMapper.builder().build();
    private static final String DEMO_PASSWORD = "concord-demo-123";
    private static ConsistencyChecker checker;
    private static String admin;

    @BeforeAll
    static void startEverything() throws Exception {
        stack.start();
        checker = new ConsistencyChecker(stack);
        admin = logIn("admin@concord.test");
    }

    @AfterAll
    static void stopEverything() {
        stack.close();
    }

    @AfterEach
    void bothCheckersAgree() throws Exception {
        System.out.println("[e2e] M5 checker OK: " + checker.assertConsistent());
        JsonNode report = awaitReport(r -> r.get("consistent").asBoolean() && r.get("inFlightOrders").asInt() == 0);
        System.out.println("[e2e] dashboard report: consistent, " + report.get("settledOrders").asInt()
                + " settled orders, " + report.get("kafkaRecords").asLong() + " Kafka records, "
                + report.get("duplicatesSkipped").asLong() + " duplicates skipped");
    }

    @Test
    @Order(1)
    void onlyAdminsReachTheDashboard_andItSeesEveryService() throws Exception {
        assertThat(call("GET", "/api/admin/overview", null, null).statusCode()).isEqualTo(401);
        String alice = logIn("alice@concord.test");
        assertThat(call("GET", "/api/admin/overview", alice, null).statusCode()).isEqualTo(403);
        assertThat(call("POST", "/api/admin/demo/orders", alice, "{\"count\":5}").statusCode()).isEqualTo(403);

        JsonNode overview = body(call("GET", "/api/admin/overview", admin, null));
        for (JsonNode s : overview.get("services")) {
            assertThat(s.get("up").asBoolean()).as(s.get("name").asString() + " up").isTrue();
        }
        assertThat(overview.get("services")).hasSize(7);
        assertThat(overview.get("orders").get("error").isNull()).isTrue();
    }

    @Test
    @Order(2)
    void demoBurst_settles_andEachOrdersTraceShowsWhoHandledEveryEvent() throws Exception {
        JsonNode batch = body(call("POST", "/api/admin/demo/orders", admin, "{\"count\":20}"));
        assertThat(batch.get("placed").size()).as(batch.toString()).isEqualTo(20);
        JsonNode overview = awaitOverview(o -> pending(o) == 0, Duration.ofSeconds(60));
        assertThat(overview.get("orders").get("data").get("summary").get("total").asInt()).isGreaterThanOrEqualTo(20);

        String orderId = overview.get("recentOrders").get("data").get(0).get("orderId").asString();
        JsonNode trace = awaitTrace(orderId);
        assertThat(trace.get("events").get(0).get("eventType").asString()).isEqualTo("OrderCreated");
        for (JsonNode e : trace.get("events")) {
            for (JsonNode h : e.get("handledBy")) {
                assertThat(h.get("status").asString()).as(e.get("eventType").asString() + " by "
                        + h.get("service").asString()).isEqualTo("HANDLED");
            }
        }
        assertThat(call("GET", "/api/admin/orders/" + java.util.UUID.randomUUID() + "/trace", admin, null).statusCode())
                .isEqualTo(404);
        System.out.println("[e2e] demo burst: 20 orders placed in " + batch.get("tookMs").asLong() + " ms; trace of "
                + orderId + " has " + trace.get("events").size() + " events");
    }

    /** The live demo: Payment crashes, orders pile up as stuck on the dashboard, Payment restarts, they all recover. */
    @Test
    @Order(3)
    void paymentCrash_ordersShowAsStuck_thenRecoverAfterRestart() throws Exception {
        long timedOutBefore = timedOut(awaitOverview(o -> true, Duration.ofSeconds(5)));
        stack.kill("payment-service");
        try {
            awaitOverview(o -> !serviceUp(o, "payment"), Duration.ofSeconds(10));
            JsonNode batch = body(call("POST", "/api/admin/demo/orders", admin, "{\"count\":10}"));
            assertThat(batch.get("placed").size()).as(batch.toString()).isEqualTo(10);
            // Orders whose stock is out are cancelled by Inventory without ever reaching Payment; every other one
            // waits for Payment and must show as stuck once it is older than stuck-after (10 s).
            JsonNode stuck = awaitOverview(o -> stuckCount(o) >= 1 && stuckCount(o) == pending(o), Duration.ofSeconds(40));
            System.out.println("[e2e] crash demo: payment DOWN, " + stuckCount(stuck) + " of 10 demo orders stuck"
                    + (stuckCount(stuck) < 10 ? " (the others were out of stock, so never reached Payment)" : ""));
            // with Payment's data unavailable, its rules are UNKNOWN instead of a false "consistent"
            JsonNode report = body(call("GET", "/api/admin/consistency", admin, null));
            assertThat(report.get("consistent").asBoolean()).isFalse();
            assertThat(report.get("rules").get(2).get("status").asString()).isEqualTo("UNKNOWN");
        } finally {
            stack.restart("payment-service", stack.paymentPort);
        }
        long restartedAt = System.currentTimeMillis();
        JsonNode recovered = awaitOverview(o -> serviceUp(o, "payment") && pending(o) == 0 && stuckCount(o) == 0,
                Duration.ofSeconds(60));
        assertThat(timedOut(recovered)).as("finished by Payment, not by the timeout").isEqualTo(timedOutBefore);
        System.out.println("[e2e] crash demo: recovered " + (System.currentTimeMillis() - restartedAt)
                + " ms after the restart; by status " + recovered.get("orders").get("data").get("summary").get("byStatus"));
    }

    // ---------------------------------------------------------------- helpers

    private static int pending(JsonNode overview) {
        return overview.get("orders").get("data").get("summary").get("pending").asInt();
    }

    private static long timedOut(JsonNode overview) {
        JsonNode n = overview.get("orders").get("data").get("summary").get("cancelledByReason").get("TIMEOUT");
        return n == null ? 0 : n.asLong();
    }

    private static int stuckCount(JsonNode overview) {
        return overview.get("orders").get("data").get("stuck").size();
    }

    private static boolean serviceUp(JsonNode overview, String name) {
        for (JsonNode s : overview.get("services")) {
            if (s.get("name").asString().equals(name)) {
                return s.get("up").asBoolean();
            }
        }
        throw new AssertionError("no service " + name);
    }

    private static JsonNode awaitOverview(Predicate<JsonNode> condition, Duration within) throws Exception {
        long deadline = System.currentTimeMillis() + within.toMillis();
        while (true) {
            HttpResponse<String> r = call("GET", "/api/admin/overview", admin, null);
            if (r.statusCode() == 200) {
                JsonNode overview = json.readTree(r.body());
                if (!overview.get("orders").get("data").isNull() && condition.test(overview)) {
                    return overview;
                }
            }
            assertThat(System.currentTimeMillis()).as("dashboard condition; last answer " + r.body())
                    .isLessThan(deadline);
            Thread.sleep(500);
        }
    }

    private static JsonNode awaitReport(Predicate<JsonNode> condition) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        JsonNode report;
        do {
            Thread.sleep(500);
            report = body(call("GET", "/api/admin/consistency", admin, null));
            if (condition.test(report)) {
                return report;
            }
        } while (System.currentTimeMillis() < deadline);
        throw new AssertionError("dashboard report never consistent: " + report);
    }

    /** The order's last events (notification inbox rows) may land a moment after the order settles. */
    private static JsonNode awaitTrace(String orderId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (true) {
            JsonNode trace = body(call("GET", "/api/admin/orders/" + orderId + "/trace", admin, null));
            boolean allHandled = true;
            for (JsonNode e : trace.get("events")) {
                for (JsonNode h : e.get("handledBy")) {
                    allHandled &= h.get("status").asString().equals("HANDLED");
                }
            }
            if (allHandled || System.currentTimeMillis() > deadline) {
                return trace;
            }
            Thread.sleep(250);
        }
    }

    private static String logIn(String email) throws Exception {
        HttpResponse<String> r = call("POST", "/api/auth/login", null,
                "{\"email\":\"" + email + "\",\"password\":\"" + DEMO_PASSWORD + "\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return body(r).get("accessToken").asString();
    }

    private static HttpResponse<String> call(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + stack.gatewayPort + path))
                .timeout(Duration.ofSeconds(15))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode body(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.uri() + " " + response.body()).isBetween(200, 299);
        return json.readTree(response.body());
    }
}
