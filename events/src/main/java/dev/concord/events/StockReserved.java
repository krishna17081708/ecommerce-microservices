package dev.concord.events;

import java.math.BigDecimal;

/** Inventory → Payment: stock is held. Carries the amount so Payment needs nothing from Order's database. */
public record StockReserved(String customerId, BigDecimal totalAmount, String currency) {
}
