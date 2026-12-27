package dev.concord.admin.trace;

import dev.concord.events.EventTypes;
import dev.concord.events.Topics;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who produces which topic and who reacts to which event (design §2). The admin service needs it to say, for each
 * event of an order, which services should have handled it, and to ask exactly those. A copy of the design table:
 * if a service starts handling a new event, this must change too (the consistency report would otherwise not check
 * it, and the trace would not show it).
 */
public final class Topology {

    private Topology() {
    }

    public static final Map<String, String> PRODUCER_OF_TOPIC = Map.of(
            Topics.ORDER_EVENTS, "order",
            Topics.INVENTORY_EVENTS, "inventory",
            Topics.PAYMENT_EVENTS, "payment",
            Topics.AUTH_EVENTS, "auth");

    /** service → event types it records in its inbox. */
    public static final Map<String, Set<String>> HANDLED_BY = Map.of(
            "order", Set.of(EventTypes.STOCK_REJECTED, EventTypes.PAYMENT_SUCCEEDED, EventTypes.PAYMENT_FAILED),
            "inventory", Set.of(EventTypes.ORDER_CREATED, EventTypes.ORDER_CONFIRMED, EventTypes.ORDER_CANCELLED),
            "payment", Set.of(EventTypes.STOCK_RESERVED, EventTypes.ORDER_CANCELLED, EventTypes.USER_REGISTERED),
            "notification", Set.of(EventTypes.ORDER_CONFIRMED, EventTypes.ORDER_CANCELLED));

    public static List<String> handlersOf(String eventType) {
        return HANDLED_BY.entrySet().stream().filter(e -> e.getValue().contains(eventType)).map(Map.Entry::getKey)
                .sorted().toList();
    }
}
