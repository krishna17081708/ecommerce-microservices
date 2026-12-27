package dev.concord.order.catalog;

import java.math.BigDecimal;

/** What Order needs to know about a product at order time: name and current price. */
public record ProductInfo(String id, String name, BigDecimal price, String currency) {
}
