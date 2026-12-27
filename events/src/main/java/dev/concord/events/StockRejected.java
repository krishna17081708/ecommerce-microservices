package dev.concord.events;

import java.util.List;

/** Inventory → Order: not enough stock for at least one item; nothing was reserved. */
public record StockRejected(String reason, List<String> shortProductIds) {
}
