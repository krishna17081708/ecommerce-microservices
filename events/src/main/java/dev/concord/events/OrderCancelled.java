package dev.concord.events;

/**
 * Order → everyone: final state CANCELLED. The single trigger for compensation (decision D6): Inventory releases
 * stock and Payment refunds, whatever the reason.
 */
public record OrderCancelled(String customerId, CancelReason reason) {

    public enum CancelReason { OUT_OF_STOCK, PAYMENT_FAILED, TIMEOUT }
}
