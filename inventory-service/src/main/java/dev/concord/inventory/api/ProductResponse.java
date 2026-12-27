package dev.concord.inventory.api;

import dev.concord.inventory.product.Product;

import java.math.BigDecimal;

/** A product as the API shows it. Order's catalogue client reads id, name, price and currency. */
public record ProductResponse(String id, String name, BigDecimal price, String currency, int available) {

    static ProductResponse from(Product p) {
        return new ProductResponse(p.getId(), p.getName(), p.getPrice(), p.getCurrency(), p.getAvailable());
    }
}
