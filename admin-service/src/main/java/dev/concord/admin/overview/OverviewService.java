package dev.concord.admin.overview;

import dev.concord.admin.AdminProperties;
import dev.concord.admin.client.ServiceClient;
import dev.concord.admin.client.Views.AdminOrder;
import dev.concord.admin.client.Views.OrderSummary;
import dev.concord.admin.client.Views.StockRow;
import dev.concord.admin.health.HealthService;
import dev.concord.admin.health.HealthService.ServiceHealth;
import dev.concord.admin.overview.EventLogQueries.DeadLetter;
import dev.concord.admin.overview.EventLogQueries.LogStats;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Everything the dashboard's main page shows, in one request (the page refreshes it every 2 s). All calls run at the
 * same time on virtual threads, so the page waits for the slowest service, not for the sum of them.
 */
@Service
public class OverviewService {

    public record StuckOrder(String orderId, String customerId, Instant createdAt, long ageSeconds, String correlationId) {
    }

    public record Orders(OrderSummary summary, List<StuckOrder> stuck, long stuckAfterSeconds) {
    }

    public record DeadLetters(long total, List<DeadLetter> latest) {
    }

    public record Overview(Instant generatedAt, List<ServiceHealth> services, Section<Orders> orders,
                           Section<List<AdminOrder>> recentOrders, Section<List<StockRow>> stock,
                           Section<Map<String, Long>> reservations, Section<Map<String, Long>> payments,
                           Section<DeadLetters> deadLetters, Section<LogStats> eventLog) {
    }

    private final ServiceClient services;
    private final HealthService health;
    private final EventLogQueries log;
    private final AdminProperties properties;

    public OverviewService(ServiceClient services, HealthService health, EventLogQueries log,
                           AdminProperties properties) {
        this.services = services;
        this.health = health;
        this.log = log;
        this.properties = properties;
    }

    public Overview overview() {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Section<Orders>> orders = Section.start(pool, this::orders);
            Future<Section<List<AdminOrder>>> recent = Section.start(pool, () -> services.orders(null, 12).rows());
            Future<Section<List<StockRow>>> stock = Section.start(pool, services::stock);
            Future<Section<Map<String, Long>>> reservations = Section.start(pool, () -> services.reservations(1).byStatus());
            Future<Section<Map<String, Long>>> payments = Section.start(pool, () -> services.payments(1).byStatus());
            Future<Section<DeadLetters>> dead = Section.start(pool,
                    () -> new DeadLetters(log.deadLetterCount(), log.deadLetters(5)));
            Future<Section<LogStats>> stats = Section.start(pool, log::stats);
            List<ServiceHealth> up = health.check();
            return new Overview(Instant.now(), up, Section.join(orders), Section.join(recent), Section.join(stock),
                    Section.join(reservations), Section.join(payments), Section.join(dead), Section.join(stats));
        }
    }

    private Orders orders() {
        OrderSummary summary = services.orderSummary();
        Instant now = Instant.now();
        Duration stuckAfter = properties.stuckAfter();
        List<StuckOrder> stuck = summary.pending() == 0 ? List.of() : services.orders("PENDING", 50).rows().stream()
                .filter(o -> o.createdAt().isBefore(now.minus(stuckAfter)))
                .map(o -> new StuckOrder(o.orderId(), o.customerId(), o.createdAt(),
                        Duration.between(o.createdAt(), now).toSeconds(), o.correlationId()))
                .sorted(java.util.Comparator.comparing(StuckOrder::createdAt))
                .toList();
        return new Orders(summary, stuck, stuckAfter.toSeconds());
    }
}
