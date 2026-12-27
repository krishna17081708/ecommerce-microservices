package dev.concord.inventory.reservation;

/**
 * What Inventory has done for one order.
 *
 * <pre>
 * RESERVED ──► COMMITTED  (order confirmed, M3)
 *    └───────► RELEASED   (order cancelled, M3)
 * REJECTED                (not enough stock; nothing was taken)
 * CANCELLED               (cancellation marker: the cancel arrived before OrderCreated, M3)
 * </pre>
 */
public enum ReservationStatus {
    RESERVED, REJECTED, COMMITTED, RELEASED, CANCELLED
}
