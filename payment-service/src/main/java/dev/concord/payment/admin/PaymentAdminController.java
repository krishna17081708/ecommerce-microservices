package dev.concord.payment.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M9: Payment's read-only admin view (payments and wallets), for the admin service. Internal: not routed by the
 * gateway (D14).
 */
@RestController
public class PaymentAdminController {

    static final int MAX_ROWS = 20_000;

    private final JdbcTemplate jdbc;

    public PaymentAdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record PaymentRow(String orderId, String customerId, String status, BigDecimal amount, String failureReason,
                             Instant updatedAt) {
    }

    public record Payments(boolean truncated, Map<String, Long> byStatus, List<PaymentRow> rows) {
    }

    /**
     * One wallet. {@code reconciles} is Payment's own check of rule 3 per customer:
     * {@code openingBalance - balance == charged} (the sum of this customer's CHARGED payments).
     */
    public record WalletRow(String customerId, BigDecimal openingBalance, BigDecimal balance, BigDecimal charged,
                            String currency, boolean reconciles) {
    }

    @GetMapping("/admin/payments")
    public Payments payments(@RequestParam(defaultValue = "20000") int limit) {
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) FROM payments GROUP BY status ORDER BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); });
        List<PaymentRow> rows = jdbc.query("SELECT order_id, customer_id, status, amount, failure_reason, updated_at "
                + "FROM payments ORDER BY updated_at DESC LIMIT ?", (rs, i) -> new PaymentRow(rs.getString(1),
                rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5),
                rs.getObject(6, LocalDateTime.class).toInstant(ZoneOffset.UTC)), capped + 1);
        boolean truncated = rows.size() > capped;
        return new Payments(truncated, byStatus, truncated ? rows.subList(0, capped) : rows);
    }

    @GetMapping("/admin/wallets")
    public List<WalletRow> wallets() {
        Map<String, BigDecimal> charged = new HashMap<>();
        jdbc.query("SELECT customer_id, SUM(amount) FROM payments WHERE status = 'CHARGED' GROUP BY customer_id",
                rs -> { charged.put(rs.getString(1), rs.getBigDecimal(2)); });
        return jdbc.query("SELECT customer_id, opening_balance, balance, currency FROM customer_balances "
                + "ORDER BY customer_id", (rs, i) -> {
            BigDecimal opening = rs.getBigDecimal(2);
            BigDecimal balance = rs.getBigDecimal(3);
            BigDecimal taken = charged.getOrDefault(rs.getString(1), BigDecimal.ZERO);
            return new WalletRow(rs.getString(1), opening, balance, taken, rs.getString(4),
                    opening.subtract(balance).compareTo(taken) == 0);
        });
    }
}
