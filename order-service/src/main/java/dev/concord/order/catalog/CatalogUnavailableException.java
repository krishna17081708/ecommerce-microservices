package dev.concord.order.catalog;

/** Inventory could not be reached or answered with an error. Mapped to HTTP 503. */
public class CatalogUnavailableException extends RuntimeException {

    public CatalogUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
