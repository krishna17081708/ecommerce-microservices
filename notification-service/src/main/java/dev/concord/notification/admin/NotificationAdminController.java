package dev.concord.notification.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * M9: Notification's read-only admin view, for the admin service's rule 5 ("one notification per final order, of the
 * matching kind, for its customer"). Messages are left out: the report needs only who, what and for which order.
 * Internal: not routed by the gateway (D14).
 */
@RestController
public class NotificationAdminController {

    static final int MAX_ROWS = 20_000;

    private final JdbcTemplate jdbc;

    public NotificationAdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record NotificationRow(String orderId, String customerId, String type, String eventId, Instant createdAt) {
    }

    public record Notifications(boolean truncated, List<NotificationRow> rows) {
    }

    @GetMapping("/admin/notifications")
    public Notifications notifications(@RequestParam(defaultValue = "20000") int limit) {
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        List<NotificationRow> rows = jdbc.query("SELECT order_id, customer_id, type, event_id, created_at "
                + "FROM notifications ORDER BY id DESC LIMIT ?", (rs, i) -> new NotificationRow(rs.getString(1),
                rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, LocalDateTime.class).toInstant(ZoneOffset.UTC)), capped + 1);
        boolean truncated = rows.size() > capped;
        return new Notifications(truncated, truncated ? rows.subList(0, capped) : rows);
    }
}
