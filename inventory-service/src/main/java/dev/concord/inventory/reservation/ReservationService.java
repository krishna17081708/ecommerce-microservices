package dev.concord.inventory.reservation;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.events.StockRejected;
import dev.concord.events.StockReserved;
import dev.concord.events.Topics;
import dev.concord.inventory.product.ProductRepository;
import dev.concord.messaging.inbox.ProcessedEvents;
import dev.concord.messaging.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reacts to {@code OrderCreated}: reserve every item, or none.
 *
 * <p>Everything below happens in ONE local transaction, then the Kafka offset is committed:
 * <ol>
 *   <li>record the event id (duplicate → stop, nothing happens twice);</li>
 *   <li>skip if this order already has a reservation row (also covers the M3 cancellation marker);</li>
 *   <li>take stock item by item with the atomic conditional UPDATE, in product-id order;</li>
 *   <li>if any item is short: give back what was taken, save REJECTED, write {@code StockRejected};<br>
 *       otherwise: save RESERVED, write {@code StockReserved} — both events go through the outbox.</li>
 * </ol>
 * A crash anywhere before commit rolls back all of it, and Kafka redelivers the event.
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    private final ProductRepository products;
    private final ReservationRepository reservations;
    private final ProcessedEvents processedEvents;
    private final OutboxWriter outbox;

    public ReservationService(ProductRepository products, ReservationRepository reservations,
                              ProcessedEvents processedEvents, OutboxWriter outbox) {
        this.products = products;
        this.reservations = reservations;
        this.processedEvents = processedEvents;
        this.outbox = outbox;
    }

    @Transactional
    public ReservationStatus handleOrderCreated(EventEnvelope<OrderCreated> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return null;
        }
        String orderId = event.orderId().toString();
        if (reservations.existsById(orderId)) {
            log.info("Order {} already has a reservation; nothing to do", orderId);
            return null;
        }
        OrderCreated order = event.payload();
        if (order.items() == null || order.items().isEmpty()) {
            throw new IllegalArgumentException("OrderCreated " + event.eventId() + " has no items");
        }

        // Sorted by product id: every transaction locks product rows in the same order, so two multi-item orders
        // can't each hold one row the other is waiting for (deadlock). Same idea as lock ordering in the wallet.
        Map<String, Integer> wanted = new TreeMap<>();
        order.items().forEach(i -> wanted.merge(i.productId(), i.quantity(), Integer::sum));

        Instant now = Instant.now();
        List<String> shortOf = new ArrayList<>();
        List<Map.Entry<String, Integer>> taken = new ArrayList<>();
        for (Map.Entry<String, Integer> item : wanted.entrySet()) {
            if (products.tryTake(item.getKey(), item.getValue(), now) == 1) {
                taken.add(item);
            } else {
                shortOf.add(item.getKey());
            }
        }

        List<ReservationItem> items = wanted.entrySet().stream()
                .map(e -> new ReservationItem(e.getKey(), e.getValue())).toList();

        if (shortOf.isEmpty()) {
            reservations.save(new Reservation(orderId, order.customerId(), ReservationStatus.RESERVED,
                    order.totalAmount(), order.currency(), items));
            outbox.append(Topics.INVENTORY_EVENTS, EventEnvelope.of(
                    EventTypes.STOCK_RESERVED, event.orderId(), event.correlationId(),
                    new StockReserved(order.customerId(), order.totalAmount(), order.currency())));
            log.info("Reserved stock for order {}", orderId);
            return ReservationStatus.RESERVED;
        }

        // All or nothing: put back what this order already took. Same transaction, so nobody else ever saw it.
        taken.forEach(item -> products.giveBack(item.getKey(), item.getValue(), now));
        reservations.save(new Reservation(orderId, order.customerId(), ReservationStatus.REJECTED,
                order.totalAmount(), order.currency(), items));
        outbox.append(Topics.INVENTORY_EVENTS, EventEnvelope.of(
                EventTypes.STOCK_REJECTED, event.orderId(), event.correlationId(),
                new StockRejected("INSUFFICIENT_STOCK", shortOf)));
        log.info("Rejected order {}: not enough {}", orderId, shortOf);
        return ReservationStatus.REJECTED;
    }
}
