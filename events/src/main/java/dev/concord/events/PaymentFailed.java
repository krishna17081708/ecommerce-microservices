package dev.concord.events;

/** Payment → Order: the charge was refused; the order will be cancelled. */
public record PaymentFailed(FailureReason reason) {

    public enum FailureReason { INSUFFICIENT_FUNDS, UNKNOWN_CUSTOMER }
}
