package dev.concord.inventory.reservation;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderConfirmed;
import dev.concord.events.OrderCreated;
import dev.concord.events.StockRejected;
import dev.concord.events.StockReleased;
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
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Inventory's saga steps: reserve on {@code OrderCreated}, commit on {@code OrderConfirmed}, release on
 * {@code OrderCancelled}. Each runs in ONE local transaction (event id recorded, stock/reservation changed, outbox
 * row written), then the Kafka offset is committed.
 *
 * <p>{@code OrderCreated}, reserve every item or none:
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
        Optional<Reservation> existing = reservations.findById(orderId);
        if (existing.isPresent()) {
            // Usually the cancellation marker: the order was already cancelled, so reserve nothing.
            log.info("Order {} already has reservation status {}; nothing to do", orderId, existing.get().getStatus());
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

    /** {@code OrderConfirmed}: the reserved units are sold. Stock was already taken at reservation time. */
    @Transactional
    public ReservationStatus handleOrderConfirmed(EventEnvelope<OrderConfirmed> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return null;
        }
        String orderId = event.orderId().toString();
        Optional<Reservation> found = reservations.findById(orderId);
        if (found.isEmpty() || found.get().getStatus() != ReservationStatus.RESERVED) {
            // Can't happen in a correct flow (an order is only confirmed after its stock was reserved). Log loudly.
            log.error("OrderConfirmed for order {} but reservation is {}", orderId,
                    found.map(r -> r.getStatus().name()).orElse("missing"));
            return null;
        }
        found.get().commit();
        log.info("Reservation for order {} COMMITTED", orderId);
        return ReservationStatus.COMMITTED;
    }

    /**
     * {@code OrderCancelled} (decision D6, the single compensation trigger):
     * <ul>
     *   <li>RESERVED: give every unit back (atomic UPDATE, product-id order), mark RELEASED, publish
     *       {@code StockReleased};</li>
     *   <li>no reservation yet: store a CANCELLED marker so a later {@code OrderCreated} reserves nothing;</li>
     *   <li>REJECTED / RELEASED / CANCELLED: nothing is held, nothing to do.</li>
     * </ul>
     */
    @Transactional
    public ReservationStatus handleOrderCancelled(EventEnvelope<OrderCancelled> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return null;
        }
        String orderId = event.orderId().toString();
        Optional<Reservation> found = reservations.findById(orderId);
        if (found.isEmpty()) {
            reservations.save(Reservation.cancelledMarker(orderId, event.payload().customerId()));
            log.info("Order {} cancelled before OrderCreated was handled; marker stored", orderId);
            return ReservationStatus.CANCELLED;
        }
        Reservation reservation = found.get();
        if (reservation.getStatus() == ReservationStatus.COMMITTED) {
            log.error("OrderCancelled for order {} whose reservation is already COMMITTED; ignored", orderId);
            return null;
        }
        if (reservation.getStatus() != ReservationStatus.RESERVED) {
            log.info("Order {} cancelled; reservation is {}, nothing to release", orderId, reservation.getStatus());
            return null;
        }
        Instant now = Instant.now();
        List<ReservationItem> items = reservation.getItems().stream()
                .sorted(Comparator.comparing(ReservationItem::getProductId)) // same lock order as reserving
                .toList();
        items.forEach(item -> products.giveBack(item.getProductId(), item.getQuantity(), now));
        reservation.release();
        outbox.append(Topics.INVENTORY_EVENTS, EventEnvelope.of(EventTypes.STOCK_RELEASED, event.orderId(),
                event.correlationId(), new StockReleased(items.stream()
                        .map(i -> new StockReleased.Item(i.getProductId(), i.getQuantity())).toList())));
        log.info("Released stock for cancelled order {}", orderId);
        return ReservationStatus.RELEASED;
    }
}
