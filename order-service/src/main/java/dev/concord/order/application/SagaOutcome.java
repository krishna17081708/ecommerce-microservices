package dev.concord.order.application;

/** What Order did with one saga event (returned for logging and tests). */
public enum SagaOutcome {
    /** The order moved to CONFIRMED or CANCELLED and the matching event was written to the outbox. */
    APPLIED,
    /** This event id was already processed. */
    DUPLICATE,
    /** The order was already final (for example a late PaymentSucceeded on a CANCELLED order); nothing changed. */
    IGNORED_FINAL,
    /** No such order. Should not happen, because every saga event starts from an order that was committed. */
    UNKNOWN_ORDER
}
