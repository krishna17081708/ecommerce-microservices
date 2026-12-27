package dev.concord.inventory.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M9: Inventory's read-only admin view (stock per product and reservations), for the admin service. Internal: not
 * routed by the gateway (D14). Plain SQL, so an export doesn't load each reservation's items one query at a time.
 */
@RestController
public class InventoryAdminController {

    static final int MAX_ROWS = 20_000;

    private final JdbcTemplate jdbc;

    public InventoryAdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One product's stock. {@code reconciles} is Inventory's own check of rule 2:
     * {@code stockReceived - available == reserved + committed}.
     */
    public record StockRow(String productId, String name, int stockReceived, int available, int reserved,
                           int committed, boolean reconciles) {
    }

    public record ReservationItem(String productId, int quantity) {
    }

    public record ReservationRow(String orderId, String status, List<ReservationItem> items) {
    }

    public record Reservations(boolean truncated, Map<String, Long> byStatus, List<ReservationRow> rows) {
    }

    @GetMapping("/admin/stock")
    public List<StockRow> stock() {
        Map<String, int[]> held = new HashMap<>(); // productId -> [reserved, committed]
        jdbc.query("SELECT ri.product_id, r.status, SUM(ri.quantity) FROM reservation_items ri "
                + "JOIN reservations r ON r.order_id = ri.order_id WHERE r.status IN ('RESERVED', 'COMMITTED') "
                + "GROUP BY ri.product_id, r.status", rs -> {
            int[] h = held.computeIfAbsent(rs.getString(1), k -> new int[2]);
            h[rs.getString(2).equals("RESERVED") ? 0 : 1] = rs.getInt(3);
        });
        return jdbc.query("SELECT id, name, stock_received, available FROM products ORDER BY id", (rs, i) -> {
            int[] h = held.getOrDefault(rs.getString(1), new int[2]);
            int received = rs.getInt(3);
            int available = rs.getInt(4);
            return new StockRow(rs.getString(1), rs.getString(2), received, available, h[0], h[1],
                    received - available == h[0] + h[1]);
        });
    }

    /** Newest first, with items; {@code byStatus} counts all reservations, not only the rows returned. */
    @GetMapping("/admin/reservations")
    public Reservations reservations(@RequestParam(defaultValue = "20000") int limit) {
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) FROM reservations GROUP BY status ORDER BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); });
        List<String[]> heads = jdbc.query("SELECT order_id, status FROM reservations ORDER BY created_at DESC LIMIT ?",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, capped + 1);
        boolean truncated = heads.size() > capped;
        if (truncated) {
            heads = heads.subList(0, capped);
        }
        Map<String, List<ReservationItem>> items = new HashMap<>();
        for (int from = 0; from < heads.size(); from += 1000) {
            List<String[]> chunk = heads.subList(from, Math.min(heads.size(), from + 1000));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT order_id, product_id, quantity FROM reservation_items WHERE order_id IN (" + marks + ")",
                    rs -> {
                        items.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                                .add(new ReservationItem(rs.getString(2), rs.getInt(3)));
                    }, chunk.stream().map(h -> h[0]).toArray());
        }
        List<ReservationRow> rows = heads.stream()
                .map(h -> new ReservationRow(h[0], h[1], items.getOrDefault(h[0], List.of()))).toList();
        return new Reservations(truncated, byStatus, rows);
    }
}
