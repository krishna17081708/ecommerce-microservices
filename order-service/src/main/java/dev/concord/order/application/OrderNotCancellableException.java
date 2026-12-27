package dev.concord.order.application;

import dev.concord.order.domain.OrderStatus;

/**
 * The customer asked to cancel an order that is already final (CONFIRMED, or CANCELLED for another reason).
 * Becomes 409 Conflict: the request was valid, but the order's state no longer allows it.
 */
public class OrderNotCancellableException extends RuntimeException {

    private final OrderStatus status;

    public OrderNotCancellableException(String orderId, OrderStatus status) {
        super("Order " + orderId + " is already " + status + " and can no longer be cancelled");
        this.status = status;
    }

    public OrderStatus getStatus() {
        return status;
    }
}
