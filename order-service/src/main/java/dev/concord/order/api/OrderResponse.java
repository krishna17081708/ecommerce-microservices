package dev.concord.order.api;

import dev.concord.order.domain.Order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** What the API returns for an order. A separate class from the entity, so the database shape can change freely. */
public record OrderResponse(
        String orderId,
        String status,
        BigDecimal totalAmount,
        String currency,
        String cancelReason,
        Instant createdAt,
        List<Line> items) {

    public record Line(String productId, String productName, BigDecimal unitPrice, int quantity) {
    }

    static OrderResponse from(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getStatus().name(),
                order.getTotalAmount(),
                order.getCurrency(),
                order.getCancelReason() == null ? null : order.getCancelReason().name(),
                order.getCreatedAt(),
                order.getLines().stream()
                        .map(l -> new Line(l.getProductId(), l.getProductName(), l.getUnitPrice(), l.getQuantity()))
                        .toList());
    }
}
