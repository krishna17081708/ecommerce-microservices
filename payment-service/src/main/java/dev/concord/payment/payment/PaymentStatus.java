package dev.concord.payment.payment;

/**
 * What Payment has done for one order.
 *
 * <pre>
 * CHARGED ──► REFUNDED       (the order was cancelled after the charge)
 * FAILED                     (not enough money, or unknown customer; nothing was taken)
 * CANCELLED_BEFORE_CHARGE    (cancellation marker: OrderCancelled arrived before StockReserved,
 *                             so a later StockReserved must never charge)
 * </pre>
 */
public enum PaymentStatus {
    CHARGED, FAILED, REFUNDED, CANCELLED_BEFORE_CHARGE
}
