package dev.concord.admin.client;

import dev.concord.admin.AdminProperties;
import dev.concord.admin.client.Views.AdminOrder;
import dev.concord.admin.client.Views.Notifications;
import dev.concord.admin.client.Views.OrderList;
import dev.concord.admin.client.Views.OrderSummary;
import dev.concord.admin.client.Views.OutboxView;
import dev.concord.admin.client.Views.Payments;
import dev.concord.admin.client.Views.ProcessedView;
import dev.concord.admin.client.Views.Product;
import dev.concord.admin.client.Views.Reservations;
import dev.concord.admin.client.Views.StockRow;
import dev.concord.admin.client.Views.UserRow;
import dev.concord.admin.client.Views.WalletRow;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Calls the services' internal admin views directly (their own ports, not the gateway: the admin service is inside
 * the trust boundary, D11). Short timeouts, because the dashboard is most useful exactly when a service is down: a
 * stopped service must turn into "unavailable" within a second or two, not hang the whole page.
 */
@Component
public class ServiceClient {

    /** Services with an outbox (they publish events). Notification only consumes. */
    public static final List<String> PUBLISHERS = List.of("order", "inventory", "payment", "auth");
    /** Services with an inbox (they consume events). */
    public static final List<String> CONSUMERS = List.of("order", "inventory", "payment", "notification");

    private final AdminProperties properties;
    private final RestClient client;

    public ServiceClient(AdminProperties properties) {
        this.properties = properties;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(Duration.ofSeconds(8)); // exports of thousands of rows can take a moment
        this.client = RestClient.builder().requestFactory(factory).build(); // Jackson 3 converter is picked up by default
    }

    public OrderSummary orderSummary() {
        return get("order", b -> b.path("/admin/orders/summary").build(), OrderSummary.class);
    }

    public OrderList orders(String status, int limit) {
        return get("order", b -> {
            b.path("/admin/orders").queryParam("limit", limit);
            if (status != null) {
                b.queryParam("status", status);
            }
            return b.build();
        }, OrderList.class);
    }

    public AdminOrder order(String orderId) {
        return get("order", b -> b.path("/admin/orders/{id}").build(orderId), AdminOrder.class);
    }

    public List<StockRow> stock() {
        return get("inventory", b -> b.path("/admin/stock").build(), new ParameterizedTypeReference<>() { });
    }

    public Reservations reservations(int limit) {
        return get("inventory", b -> b.path("/admin/reservations").queryParam("limit", limit).build(), Reservations.class);
    }

    public List<Product> products() {
        return get("inventory", b -> b.path("/products").build(), new ParameterizedTypeReference<>() { });
    }

    public Payments payments(int limit) {
        return get("payment", b -> b.path("/admin/payments").queryParam("limit", limit).build(), Payments.class);
    }

    public List<WalletRow> wallets() {
        return get("payment", b -> b.path("/admin/wallets").build(), new ParameterizedTypeReference<>() { });
    }

    public Notifications notifications(int limit) {
        return get("notification", b -> b.path("/admin/notifications").queryParam("limit", limit).build(),
                Notifications.class);
    }

    public List<UserRow> users() {
        return get("auth", b -> b.path("/admin/users").build(), new ParameterizedTypeReference<>() { });
    }

    public OutboxView outbox(String service) {
        return get(service, b -> b.path("/admin/outbox").build(), OutboxView.class);
    }

    public ProcessedView processed(String service) {
        return get(service, b -> b.path("/admin/processed").build(), ProcessedView.class);
    }

    public ProcessedView processed(String service, List<String> eventIds) {
        return get(service, b -> b.path("/admin/processed").queryParam("eventId", eventIds.toArray()).build(),
                ProcessedView.class);
    }

    /** Places an order directly at the Order service, as {@code customerId} (demo load only). */
    public AdminOrder placeOrder(String customerId, String correlationId, List<Map<String, Object>> items) {
        return client.post().uri(properties.url("order") + "/orders")
                .header("X-Customer-Id", customerId)
                .header("X-Correlation-Id", correlationId)
                .body(Map.of("items", items))
                .retrieve().body(AdminOrder.class);
    }

    private <T> T get(String service, Function<UriBuilder, URI> uri, Class<T> type) {
        return client.get().uri(properties.url(service), uri).retrieve().body(type);
    }

    private <T> T get(String service, Function<UriBuilder, URI> uri, ParameterizedTypeReference<T> type) {
        return client.get().uri(properties.url(service), uri).retrieve().body(type);
    }
}
