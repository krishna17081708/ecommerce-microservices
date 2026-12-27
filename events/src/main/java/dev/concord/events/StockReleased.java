package dev.concord.events;

import java.util.List;

/** Inventory → everyone (audit): a reservation was released after the order was cancelled; these units are back. */
public record StockReleased(List<Item> items) {

    public record Item(String productId, int quantity) {
    }
}
