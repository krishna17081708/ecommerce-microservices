package dev.concord.e2e;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/** The services' public HTTP APIs, as the proof tests use them (black box: no access to service internals). */
final class ConcordClient {

    private final ConcordStack stack;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json = JsonMapper.builder().build();

    ConcordClient(ConcordStack stack) {
        this.stack = stack;
    }

    /**
     * Places a one-line order. Returns the order id on 201, empty on anything else: a 503 (Inventory down, D7), a
     * refused connection (Order down) or a connection cut mid-request. In that last case the order may or may not
     * have been saved; the consistency checker looks at every order in the database, so it covers those too.
     */
    Optional<String> tryPlaceOrder(String customer, String productId, int quantity) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                    URI.create("http://localhost:" + stack.orderPort + "/orders"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .header("X-Customer-Id", customer)
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":" + quantity + "}]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 201
                    ? Optional.of(json.readTree(response.body()).get("orderId").asString())
                    : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    String placeOrder(String customer, String productId, int quantity) {
        return tryPlaceOrder(customer, productId, quantity)
                .orElseThrow(() -> new AssertionError("order was not accepted"));
    }

    /** Polls GET /orders/{id} until the order is CONFIRMED or CANCELLED. Tolerates Order being down meanwhile. */
    JsonNode awaitFinal(String customer, String orderId, Duration within) throws Exception {
        long deadline = System.currentTimeMillis() + within.toMillis();
        String last = "unknown";
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                URI.create("http://localhost:" + stack.orderPort + "/orders/" + orderId))
                        .timeout(Duration.ofSeconds(5)).header("X-Customer-Id", customer).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    JsonNode order = json.readTree(response.body());
                    last = order.get("status").asString();
                    if (!last.equals("PENDING")) {
                        return order;
                    }
                }
            } catch (IOException orderDown) {
                last = "unreachable";
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Order " + orderId + " still " + last + " after " + within.toSeconds() + " s");
    }

    int stock(String productId) throws Exception {
        return get(stack.inventoryPort, "/products/" + productId).get("available").asInt();
    }

    BigDecimal balance(String customer) throws Exception {
        return get(stack.paymentPort, "/balances/" + customer).get("balance").decimalValue();
    }

    private JsonNode get(int port, String path) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new AssertionError(path + " → " + response.statusCode() + " " + response.body());
        }
        return json.readTree(response.body());
    }
}
