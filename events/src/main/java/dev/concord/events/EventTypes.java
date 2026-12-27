package dev.concord.events;

/** Event type names, exactly as they appear in {@link EventEnvelope#eventType()} and the event-type header. */
public final class EventTypes {

    public static final String ORDER_CREATED = "OrderCreated";
    public static final String ORDER_CONFIRMED = "OrderConfirmed";
    public static final String ORDER_CANCELLED = "OrderCancelled";

    public static final String STOCK_RESERVED = "StockReserved";
    public static final String STOCK_REJECTED = "StockRejected";
    public static final String STOCK_RELEASED = "StockReleased";

    public static final String PAYMENT_SUCCEEDED = "PaymentSucceeded";
    public static final String PAYMENT_FAILED = "PaymentFailed";
    public static final String PAYMENT_REFUNDED = "PaymentRefunded";

    public static final String USER_REGISTERED = "UserRegistered";

    /** Kafka header that carries the event type, so a consumer can skip events it doesn't handle without parsing. */
    public static final String HEADER = "eventType";

    private EventTypes() {
    }
}
