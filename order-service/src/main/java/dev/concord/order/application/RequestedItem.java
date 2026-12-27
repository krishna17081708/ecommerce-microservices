package dev.concord.order.application;

/** What the customer asks for: a product and how many. Prices are never taken from the client. */
public record RequestedItem(String productId, int quantity) {
}
