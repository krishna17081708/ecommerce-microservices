package dev.concord.events;

import java.math.BigDecimal;
import java.util.UUID;

/** Payment → Order: the customer was charged. */
public record PaymentSucceeded(UUID paymentId, BigDecimal amount) {
}
