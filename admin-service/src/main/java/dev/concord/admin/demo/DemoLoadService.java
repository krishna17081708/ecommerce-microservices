package dev.concord.admin.demo;

import dev.concord.admin.AdminProperties;
import dev.concord.admin.client.ServiceClient;
import dev.concord.admin.client.Views.AdminOrder;
import dev.concord.admin.client.Views.Product;
import dev.concord.admin.overview.Section;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The dashboard's "place demo orders" button: real orders through the real Order API, for the seeded demo customers,
 * so a live demo has traffic to watch. Orders are placed one after another (a few hundred ms for 20), each with a
 * correlation id {@code demo-<batch>-<n>} so they can be found in the logs.
 *
 * <p>It calls the Order service directly as each customer ({@code X-Customer-Id}), which only works from inside the
 * trust boundary (D11); from outside, only an ADMIN token reaches this code at all.
 */
@Service
public class DemoLoadService {

    private static final Logger log = LoggerFactory.getLogger(DemoLoadService.class);

    public record Failure(int n, String customerId, String reason) {
    }

    public record DemoBatch(String batchId, int requested, List<String> placed, List<Failure> failed,
                            Instant startedAt, long tookMs) {
    }

    private final ServiceClient services;
    private final AdminProperties properties;

    public DemoLoadService(ServiceClient services, AdminProperties properties) {
        this.services = services;
        this.properties = properties;
    }

    public DemoBatch place(int count) {
        if (count < 1 || count > properties.demo().maxOrders()) {
            throw new IllegalArgumentException("count must be 1-" + properties.demo().maxOrders());
        }
        List<Product> products = services.products(); // fails fast (503-ish) if Inventory is down
        if (products.isEmpty()) {
            throw new IllegalStateException("Inventory has no products");
        }
        String batch = UUID.randomUUID().toString().substring(0, 8);
        Instant started = Instant.now();
        List<String> customers = properties.demo().customers();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        List<String> placed = new ArrayList<>();
        List<Failure> failed = new ArrayList<>();
        for (int n = 1; n <= count; n++) {
            String customer = customers.get(random.nextInt(customers.size()));
            Product product = products.get(random.nextInt(products.size()));
            List<Map<String, Object>> items = List.of(Map.of("productId", product.id(),
                    "quantity", 1 + random.nextInt(2)));
            try {
                AdminOrder order = services.placeOrder(customer, "demo-" + batch + "-" + n, items);
                placed.add(order.orderId());
            } catch (RestClientResponseException e) {
                failed.add(new Failure(n, customer, "HTTP " + e.getStatusCode().value()));
            } catch (RuntimeException e) {
                failed.add(new Failure(n, customer, Section.describeError(e)));
            }
        }
        long took = java.time.Duration.between(started, Instant.now()).toMillis();
        log.info("Demo batch {}: {} placed, {} failed in {} ms", batch, placed.size(), failed.size(), took);
        return new DemoBatch(batch, count, placed, failed, started, took);
    }
}
