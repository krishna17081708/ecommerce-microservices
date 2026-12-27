package dev.concord.events;

import java.math.BigDecimal;

/** One product line of an order, with the price snapshot taken when the order was created. */
public record OrderLineItem(String productId, int quantity, BigDecimal unitPrice) {
}
