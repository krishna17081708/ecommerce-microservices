package dev.concord.inventory;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.events.OrderLineItem;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Builds OrderCreated events for tests. */
final class InventoryTestSupport {

    private InventoryTestSupport() {
    }

    record Line(String productId, int quantity) {
    }

    static Line line(String productId, int quantity) {
        return new Line(productId, quantity);
    }

    static EventEnvelope<OrderCreated> orderCreated(Line... lines) {
        List<OrderLineItem> items = Arrays.stream(lines)
                .map(l -> new OrderLineItem(l.productId(), l.quantity(), new BigDecimal("100.00"))).toList();
        BigDecimal total = new BigDecimal("100.00").multiply(BigDecimal.valueOf(
                Arrays.stream(lines).mapToInt(Line::quantity).sum()));
        return EventEnvelope.of(EventTypes.ORDER_CREATED, UUID.randomUUID(), "corr-" + UUID.randomUUID(),
                new OrderCreated("cust-" + UUID.randomUUID(), items, total, "INR"));
    }

    static String uniqueProductId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
