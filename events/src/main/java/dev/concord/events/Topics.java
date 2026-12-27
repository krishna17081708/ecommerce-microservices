package dev.concord.events;

/** One topic per producing service (decision D5). Created by infra/kafka/create-topics.sh. */
public final class Topics {

    public static final String ORDER_EVENTS = "order.events";
    public static final String INVENTORY_EVENTS = "inventory.events";
    public static final String PAYMENT_EVENTS = "payment.events";
    /** Account events from Auth (M8.5); key = user id, not order id. */
    public static final String AUTH_EVENTS = "auth.events";

    private Topics() {
    }
}
