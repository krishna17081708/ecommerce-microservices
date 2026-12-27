package dev.concord.events;

/**
 * Order → everyone: final state CANCELLED. The single trigger for compensation (decision D6): Inventory releases
 * stock and Payment refunds, whatever the reason.
 *
 * <p>{@code CANCELLED_BY_CUSTOMER} (M8.5): the customer cancelled while the order was still PENDING. It travels the
 * same compensation path as {@code TIMEOUT}: release stock if it was held, refund if it was charged.
 */
public record OrderCancelled(String customerId, CancelReason reason) {

    public enum CancelReason { OUT_OF_STOCK, PAYMENT_FAILED, TIMEOUT, CANCELLED_BY_CUSTOMER }
}
