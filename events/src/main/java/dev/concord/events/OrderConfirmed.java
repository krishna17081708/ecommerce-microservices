package dev.concord.events;

import java.math.BigDecimal;

/** Order → everyone: final state CONFIRMED. Inventory commits the reservation; Notification informs the customer. */
public record OrderConfirmed(String customerId, BigDecimal totalAmount) {
}
