package dev.concord.events;

import java.math.BigDecimal;
import java.util.List;

/** Order → everyone: a new order is PENDING. Inventory reacts by reserving stock. */
public record OrderCreated(String customerId, List<OrderLineItem> items, BigDecimal totalAmount, String currency) {
}
