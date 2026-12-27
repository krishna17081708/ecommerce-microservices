package dev.concord.order.application;

/** The request is well-formed but makes no sense as an order (mapped to HTTP 400). */
public class InvalidOrderException extends RuntimeException {

    public InvalidOrderException(String message) {
        super(message);
    }
}
