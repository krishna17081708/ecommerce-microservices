package dev.concord.order.domain;

/** Thrown when code tries a move the state machine forbids, for example CONFIRMED → PENDING. */
public class IllegalOrderTransitionException extends RuntimeException {

    public IllegalOrderTransitionException(String orderId, OrderStatus from, OrderStatus to) {
        super("Order " + orderId + " cannot move from " + from + " to " + to);
    }
}
