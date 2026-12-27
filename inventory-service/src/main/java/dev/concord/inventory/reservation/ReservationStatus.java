package dev.concord.inventory.reservation;

/**
 * What Inventory has done for one order.
 *
 * <pre>
 * RESERVED ──► COMMITTED  (order confirmed)
 *    └───────► RELEASED   (order cancelled; units given back)
 * REJECTED                (not enough stock; nothing was taken)
 * CANCELLED               (cancellation marker: the cancel arrived before OrderCreated)
 * </pre>
 */
public enum ReservationStatus {
    RESERVED, REJECTED, COMMITTED, RELEASED, CANCELLED
}
