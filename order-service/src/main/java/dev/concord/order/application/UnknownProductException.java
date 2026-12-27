package dev.concord.order.application;

import java.util.List;

/** Some requested products don't exist in the catalogue (mapped to HTTP 422). */
public class UnknownProductException extends RuntimeException {

    private final List<String> productIds;

    public UnknownProductException(List<String> productIds) {
        super("Unknown products: " + productIds);
        this.productIds = List.copyOf(productIds);
    }

    public List<String> getProductIds() {
        return productIds;
    }
}
