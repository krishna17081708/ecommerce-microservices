package dev.concord.events;

import java.math.BigDecimal;
import java.util.UUID;

/** Payment → everyone: money returned because the order was cancelled after the charge. */
public record PaymentRefunded(UUID paymentId, BigDecimal amount) {
}
