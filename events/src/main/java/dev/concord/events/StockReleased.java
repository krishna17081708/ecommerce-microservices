package dev.concord.events;

import java.util.List;

/** Inventory → everyone (audit): a reservation was released after the order was cancelled. */
public record StockReleased(List<OrderLineItem> items) {
}
