package dev.concord.order.admin;

import dev.concord.order.api.OrderNotFoundException;
import dev.concord.order.timeout.OrderTimeoutProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M9: Order's read-only admin view, for the admin service (dashboard, consistency report, event trace).
 *
 * <p>Internal: the gateway routes no path here (D14); only the admin service calls it, inside the network. Reads use
 * plain SQL instead of the JPA entities: an export of thousands of orders with their lines would otherwise load each
 * order's lines one query at a time (the N+1 problem). Results are capped; {@code truncated} says when the cap hit.
 */
@RestController
@RequestMapping("/admin/orders")
public class OrderAdminController {

    static final int MAX_ROWS = 20_000;
    private static final Set<String> STATUSES = Set.of("PENDING", "CONFIRMED", "CANCELLED");

    private final JdbcTemplate jdbc;
    private final OrderTimeoutProperties timeout;

    public OrderAdminController(JdbcTemplate jdbc, OrderTimeoutProperties timeout) {
        this.jdbc = jdbc;
        this.timeout = timeout;
    }

    public record Item(String productId, String productName, BigDecimal unitPrice, int quantity) {
    }

    public record AdminOrder(String orderId, String customerId, String status, String cancelReason,
                             BigDecimal totalAmount, String currency, String correlationId, Instant createdAt,
                             Instant updatedAt, List<Item> items) {
    }

    public record OrderList(long timeoutSeconds, boolean truncated, List<AdminOrder> rows) {
    }

    public record Summary(long total, Map<String, Long> byStatus, Map<String, Long> cancelledByReason,
                          long pending, Instant oldestPendingCreatedAt, long timeoutSeconds, Instant now) {
    }

    /** Newest first; optionally one status. With lines (product and quantity), so the report can compare them. */
    @GetMapping
    public OrderList list(@RequestParam(required = false) String status,
                          @RequestParam(defaultValue = "200") int limit) {
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        List<Object> args = new ArrayList<>();
        String where = "";
        if (status != null) {
            if (!STATUSES.contains(status)) {
                throw new IllegalArgumentException("status must be one of " + STATUSES);
            }
            where = " WHERE status = ?";
            args.add(status);
        }
        args.add(capped + 1);
        List<AdminOrder> rows = jdbc.query("SELECT id, customer_id, status, cancel_reason, total_amount, currency, "
                + "correlation_id, created_at, updated_at FROM orders" + where
                + " ORDER BY created_at DESC LIMIT ?", OrderAdminController::order, args.toArray());
        boolean truncated = rows.size() > capped;
        if (truncated) {
            rows = rows.subList(0, capped);
        }
        return new OrderList(timeout.pendingTimeout().toSeconds(), truncated, withItems(rows));
    }

    @GetMapping("/summary")
    public Summary summary() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        STATUSES.stream().sorted().forEach(s -> byStatus.put(s, 0L));
        jdbc.query("SELECT status, COUNT(*) FROM orders GROUP BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); });
        Map<String, Long> reasons = new LinkedHashMap<>();
        jdbc.query("SELECT cancel_reason, COUNT(*) FROM orders WHERE status = 'CANCELLED' GROUP BY cancel_reason "
                + "ORDER BY cancel_reason", rs -> { reasons.put(rs.getString(1), rs.getLong(2)); });
        LocalDateTime oldest = jdbc.queryForObject("SELECT MIN(created_at) FROM orders WHERE status = 'PENDING'",
                LocalDateTime.class);
        long total = byStatus.values().stream().mapToLong(Long::longValue).sum();
        return new Summary(total, byStatus, reasons, byStatus.get("PENDING"),
                oldest == null ? null : oldest.toInstant(ZoneOffset.UTC), timeout.pendingTimeout().toSeconds(), Instant.now());
    }

    @GetMapping("/{orderId}")
    public AdminOrder one(@PathVariable String orderId) {
        List<AdminOrder> rows = jdbc.query("SELECT id, customer_id, status, cancel_reason, total_amount, currency, "
                + "correlation_id, created_at, updated_at FROM orders WHERE id = ?", OrderAdminController::order, orderId);
        if (rows.isEmpty()) {
            throw new OrderNotFoundException(orderId);
        }
        return withItems(rows).getFirst();
    }

    /** Adds the lines with one query per 1,000 orders instead of one per order. */
    private List<AdminOrder> withItems(List<AdminOrder> orders) {
        Map<String, List<Item>> items = new HashMap<>();
        for (int from = 0; from < orders.size(); from += 1000) {
            List<AdminOrder> chunk = orders.subList(from, Math.min(orders.size(), from + 1000));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT order_id, product_id, product_name, unit_price, quantity FROM order_items "
                    + "WHERE order_id IN (" + marks + ") ORDER BY order_id, product_id", rs -> {
                items.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Item(rs.getString(2),
                        rs.getString(3), rs.getBigDecimal(4), rs.getInt(5)));
            }, chunk.stream().map(AdminOrder::orderId).toArray());
        }
        return orders.stream().map(o -> new AdminOrder(o.orderId(), o.customerId(), o.status(), o.cancelReason(),
                o.totalAmount(), o.currency(), o.correlationId(), o.createdAt(), o.updatedAt(),
                items.getOrDefault(o.orderId(), List.of()))).toList();
    }

    private static AdminOrder order(ResultSet rs, int row) throws SQLException {
        return new AdminOrder(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5),
                rs.getString(6), rs.getString(7), utc(rs, 8), utc(rs, 9), List.of());
    }

    /**
     * Timestamps are stored as UTC wall-clock values (hibernate.jdbc.time_zone: UTC). Reading them with
     * {@code getTimestamp} would apply the JVM's time zone instead, so read the plain value and say it is UTC.
     */
    static Instant utc(ResultSet rs, int column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
