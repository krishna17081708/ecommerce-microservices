package dev.concord.inventory;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.OrderConfirmed;
import dev.concord.events.OrderCreated;
import dev.concord.inventory.product.Product;
import dev.concord.inventory.product.ProductRepository;
import dev.concord.inventory.reservation.ReservationRepository;
import dev.concord.inventory.reservation.ReservationService;
import dev.concord.inventory.reservation.ReservationStatus;
import dev.concord.messaging.inbox.ProcessedEventRepository;
import dev.concord.messaging.inbox.ProcessedEvents;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.UUID;

import static dev.concord.inventory.InventoryTestSupport.line;
import static dev.concord.inventory.InventoryTestSupport.orderCreated;
import static dev.concord.inventory.InventoryTestSupport.uniqueProductId;
import static org.assertj.core.api.Assertions.assertThat;

/** M3: Inventory's reactions to the order's final state, the cancellation marker, and duplicate detection. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class ReservationCompensationTest {

    @Autowired ReservationService reservationService;
    @Autowired ProductRepository products;
    @Autowired ReservationRepository reservations;
    @Autowired OutboxRepository outbox;
    @Autowired ProcessedEvents processedEvents;
    @Autowired ProcessedEventRepository processedEventRepository;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired ObjectMapper objectMapper;

    @Test
    void orderConfirmed_commitsTheReservation_stockStaysTaken() {
        String p = product(10);
        EventEnvelope<OrderCreated> created = orderCreated(line(p, 3));
        reservationService.handleOrderCreated(created);

        assertThat(reservationService.handleOrderConfirmed(confirmed(created.orderId())))
                .isEqualTo(ReservationStatus.COMMITTED);

        assertThat(statusOf(created.orderId())).isEqualTo(ReservationStatus.COMMITTED);
        assertThat(stockOf(p)).isEqualTo(7);
    }

    @Test
    void orderCancelled_releasesTheReservation_givesStockBack_publishesStockReleasedOnce() {
        String a = product(10);
        String b = product(5);
        EventEnvelope<OrderCreated> created = orderCreated(line(b, 2), line(a, 4));
        reservationService.handleOrderCreated(created);
        assertThat(stockOf(a)).isEqualTo(6);

        EventEnvelope<OrderCancelled> cancelled = cancelled(created.orderId(), created.payload().customerId());
        assertThat(reservationService.handleOrderCancelled(cancelled)).isEqualTo(ReservationStatus.RELEASED);
        assertThat(reservationService.handleOrderCancelled(cancelled)).isNull(); // duplicate: not released twice

        assertThat(stockOf(a)).isEqualTo(10);
        assertThat(stockOf(b)).isEqualTo(5);
        assertThat(statusOf(created.orderId())).isEqualTo(ReservationStatus.RELEASED);
        var events = outbox.findByMessageKey(created.orderId().toString());
        assertThat(events).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.STOCK_RESERVED, EventTypes.STOCK_RELEASED);
        JsonNode released = objectMapper.readTree(events.get(1).getPayload()).get("payload").get("items");
        assertThat(released).hasSize(2);
        assertThat(objectMapper.readTree(events.get(1).getPayload()).get("correlationId").asString())
                .isEqualTo(cancelled.correlationId());
    }

    @Test
    void orderCancelledBeforeOrderCreated_leavesMarker_andTheLaterOrderCreatedReservesNothing() {
        String p = product(10);
        EventEnvelope<OrderCreated> created = orderCreated(line(p, 3));

        assertThat(reservationService.handleOrderCancelled(cancelled(created.orderId(), "cust-x")))
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(reservationService.handleOrderCreated(created)).isNull();

        assertThat(stockOf(p)).isEqualTo(10);
        assertThat(statusOf(created.orderId())).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(outbox.findByMessageKey(created.orderId().toString())).isEmpty();
    }

    @Test
    void orderCancelledAfterRejection_releasesNothing() {
        String p = product(1);
        EventEnvelope<OrderCreated> created = orderCreated(line(p, 2));
        assertThat(reservationService.handleOrderCreated(created)).isEqualTo(ReservationStatus.REJECTED);

        assertThat(reservationService.handleOrderCancelled(cancelled(created.orderId(), "cust-x"))).isNull();

        assertThat(stockOf(p)).isEqualTo(1);
        assertThat(outbox.findByMessageKey(created.orderId().toString())).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.STOCK_REJECTED);
    }

    /** The inbox on its own, without any business-key check behind it (this is what M3 found broken in M2). */
    @Test
    void processedEvents_saysFirstTimeOnlyOnce_andCountsTheRedelivery() {
        UUID eventId = UUID.randomUUID();

        Boolean first = transactionTemplate.execute(s -> processedEvents.firstTime(eventId, "Test"));
        Boolean second = transactionTemplate.execute(s -> processedEvents.firstTime(eventId, "Test"));

        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(processedEventRepository.findById(eventId.toString()).orElseThrow().getDuplicateCount())
                .isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    private String product(int stock) {
        String id = uniqueProductId("comp");
        products.save(new Product(id, "Item", new BigDecimal("100.00"), "INR", stock));
        return id;
    }

    private int stockOf(String productId) {
        return products.findById(productId).orElseThrow().getAvailable();
    }

    private ReservationStatus statusOf(UUID orderId) {
        return reservations.findById(orderId.toString()).orElseThrow().getStatus();
    }

    private static EventEnvelope<OrderConfirmed> confirmed(UUID orderId) {
        return EventEnvelope.of(EventTypes.ORDER_CONFIRMED, orderId, "corr-" + UUID.randomUUID(),
                new OrderConfirmed("cust-x", new BigDecimal("300.00")));
    }

    private static EventEnvelope<OrderCancelled> cancelled(UUID orderId, String customerId) {
        return EventEnvelope.of(EventTypes.ORDER_CANCELLED, orderId, "corr-" + UUID.randomUUID(),
                new OrderCancelled(customerId, CancelReason.PAYMENT_FAILED));
    }
}
