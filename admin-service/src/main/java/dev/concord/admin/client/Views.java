package dev.concord.admin.client;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The JSON shapes of the services' internal admin views (M9), as the admin service reads them. Each service owns its
 * shape; these records are a copy, kept deliberately small. A field the admin service doesn't know is ignored, so a
 * service can add one without breaking it.
 */
public final class Views {

    private Views() {
    }

    // ---- Order
    public record OrderItem(String productId, String productName, BigDecimal unitPrice, int quantity) {
    }

    public record AdminOrder(String orderId, String customerId, String status, String cancelReason,
                             BigDecimal totalAmount, String currency, String correlationId, Instant createdAt,
                             Instant updatedAt, List<OrderItem> items) {
    }

    public record OrderList(long timeoutSeconds, boolean truncated, List<AdminOrder> rows) {
    }

    public record OrderSummary(long total, Map<String, Long> byStatus, Map<String, Long> cancelledByReason,
                               long pending, Instant oldestPendingCreatedAt, long timeoutSeconds, Instant now) {
    }

    // ---- Inventory
    public record StockRow(String productId, String name, int stockReceived, int available, int reserved,
                           int committed, boolean reconciles) {
    }

    public record ReservationItem(String productId, int quantity) {
    }

    public record ReservationRow(String orderId, String status, List<ReservationItem> items) {
    }

    public record Reservations(boolean truncated, Map<String, Long> byStatus, List<ReservationRow> rows) {
    }

    public record Product(String id, String name, BigDecimal price, String currency, int available) {
    }

    // ---- Payment
    public record PaymentRow(String orderId, String customerId, String status, BigDecimal amount, String failureReason,
                             Instant updatedAt) {
    }

    public record Payments(boolean truncated, Map<String, Long> byStatus, List<PaymentRow> rows) {
    }

    public record WalletRow(String customerId, BigDecimal openingBalance, BigDecimal balance, BigDecimal charged,
                            String currency, boolean reconciles) {
    }

    // ---- Notification
    public record NotificationRow(String orderId, String customerId, String type, String eventId, Instant createdAt) {
    }

    public record Notifications(boolean truncated, List<NotificationRow> rows) {
    }

    // ---- Auth
    public record UserRow(String userId, String role, Instant createdAt) {
    }

    // ---- shared messaging module (every service with an outbox / inbox)
    public record OutboxRow(String eventId, String topic, String messageKey, String eventType, Instant createdAt,
                            Instant publishedAt) {
    }

    public record OutboxView(long unpublished, boolean truncated, List<OutboxRow> rows) {
    }

    public record ProcessedRow(String eventId, String eventType, Instant processedAt, int duplicateCount) {
    }

    public record ProcessedView(boolean truncated, List<ProcessedRow> rows) {
    }
}
