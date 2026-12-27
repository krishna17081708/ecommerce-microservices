package dev.concord.inventory;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.inventory.product.Product;
import dev.concord.inventory.product.ProductRepository;
import dev.concord.inventory.reservation.Reservation;
import dev.concord.inventory.reservation.ReservationRepository;
import dev.concord.inventory.reservation.ReservationService;
import dev.concord.inventory.reservation.ReservationStatus;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static dev.concord.inventory.InventoryTestSupport.line;
import static dev.concord.inventory.InventoryTestSupport.orderCreated;
import static dev.concord.inventory.InventoryTestSupport.uniqueProductId;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * M2 "done when": concurrent orders for the last units never oversell. Calls the reservation service directly from
 * many threads, so the database really sees simultaneous transactions on the same row.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class StockReservationTest {

    @Autowired ReservationService reservationService;
    @Autowired ProductRepository products;
    @Autowired ReservationRepository reservations;
    @Autowired OutboxRepository outbox;
    @Autowired ObjectMapper objectMapper;

    @Test
    void flashSale_50OrdersFor10Units_exactly10Reserved_noneOversold() throws Exception {
        String productId = uniqueProductId("flash");
        products.save(new Product(productId, "Flash item", new BigDecimal("100.00"), "INR", 10));

        List<EventEnvelope<OrderCreated>> events = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            events.add(orderCreated(line(productId, 1)));
        }

        List<ReservationStatus> results = runConcurrently(events, 16);

        assertThat(results).filteredOn(s -> s == ReservationStatus.RESERVED).hasSize(10);
        assertThat(results).filteredOn(s -> s == ReservationStatus.REJECTED).hasSize(40);
        assertThat(products.findById(productId).orElseThrow().getAvailable()).isZero();
        // every order produced exactly one outcome event, matching its result
        assertThat(eventTypesFor(events)).containsOnly(EventTypes.STOCK_RESERVED, EventTypes.STOCK_REJECTED)
                .filteredOn(EventTypes.STOCK_RESERVED::equals).hasSize(10);
        assertThat(eventTypesFor(events)).hasSize(50);
    }

    @Test
    void overlappingMultiItemOrders_inOppositeOrder_noDeadlockAndCorrectStock() throws Exception {
        String a = uniqueProductId("a");
        String b = uniqueProductId("b");
        products.save(new Product(a, "A", new BigDecimal("100.00"), "INR", 100));
        products.save(new Product(b, "B", new BigDecimal("100.00"), "INR", 100));

        List<EventEnvelope<OrderCreated>> events = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            // half list A first, half list B first: without sorting this pattern invites deadlocks
            events.add(i % 2 == 0 ? orderCreated(line(a, 1), line(b, 1)) : orderCreated(line(b, 1), line(a, 1)));
        }

        List<ReservationStatus> results = runConcurrently(events, 16);

        assertThat(results).hasSize(40).containsOnly(ReservationStatus.RESERVED);
        assertThat(products.findById(a).orElseThrow().getAvailable()).isEqualTo(60);
        assertThat(products.findById(b).orElseThrow().getAvailable()).isEqualTo(60);
    }

    @Test
    void partlyAvailableOrderIsRejectedAndTakesNothing() {
        String x = uniqueProductId("x");
        String y = uniqueProductId("y");
        products.save(new Product(x, "X", new BigDecimal("100.00"), "INR", 5));
        products.save(new Product(y, "Y", new BigDecimal("100.00"), "INR", 0));
        EventEnvelope<OrderCreated> event = orderCreated(line(x, 2), line(y, 1));

        assertThat(reservationService.handleOrderCreated(event)).isEqualTo(ReservationStatus.REJECTED);

        assertThat(products.findById(x).orElseThrow().getAvailable()).isEqualTo(5); // given back
        OutboxEvent rejected = outbox.findByMessageKey(event.orderId().toString()).getFirst();
        assertThat(rejected.getEventType()).isEqualTo(EventTypes.STOCK_REJECTED);
        assertThat(objectMapper.readTree(rejected.getPayload()).get("payload").get("shortProductIds").get(0).asString())
                .isEqualTo(y);
    }

    @Test
    void sameEventDeliveredTwice_reservesOnce() {
        String p = uniqueProductId("dup");
        products.save(new Product(p, "Dup", new BigDecimal("100.00"), "INR", 10));
        EventEnvelope<OrderCreated> event = orderCreated(line(p, 3));

        assertThat(reservationService.handleOrderCreated(event)).isEqualTo(ReservationStatus.RESERVED);
        assertThat(reservationService.handleOrderCreated(event)).isNull(); // duplicate: nothing happens

        assertThat(products.findById(p).orElseThrow().getAvailable()).isEqualTo(7);
        assertThat(outbox.findByMessageKey(event.orderId().toString())).hasSize(1);
        Reservation reservation = reservations.findById(event.orderId().toString()).orElseThrow();
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.RESERVED);
    }

    @Test
    void reservedEventCarriesAmountAndCorrelationForPayment() {
        String p = uniqueProductId("pay");
        products.save(new Product(p, "Pay", new BigDecimal("100.00"), "INR", 10));
        EventEnvelope<OrderCreated> event = orderCreated(line(p, 2));

        reservationService.handleOrderCreated(event);

        var json = objectMapper.readTree(outbox.findByMessageKey(event.orderId().toString()).getFirst().getPayload());
        assertThat(json.get("eventType").asString()).isEqualTo(EventTypes.STOCK_RESERVED);
        assertThat(json.get("orderId").asString()).isEqualTo(event.orderId().toString());
        assertThat(json.get("correlationId").asString()).isEqualTo(event.correlationId());
        assertThat(json.get("payload").get("totalAmount").decimalValue()).isEqualByComparingTo("200.00");
        assertThat(json.get("payload").get("customerId").asString()).isEqualTo(event.payload().customerId());
    }

    // ---------------------------------------------------------------- helpers

    /** Starts all calls at the same moment (latch) on a thread pool; fails the test if any call threw. */
    private List<ReservationStatus> runConcurrently(List<EventEnvelope<OrderCreated>> events, int threads)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ReservationStatus>> futures = new ArrayList<>();
        for (EventEnvelope<OrderCreated> event : events) {
            futures.add(pool.submit(() -> {
                start.await();
                return reservationService.handleOrderCreated(event);
            }));
        }
        start.countDown();
        List<ReservationStatus> results = Collections.synchronizedList(new ArrayList<>());
        for (Future<ReservationStatus> f : futures) {
            results.add(f.get(60, TimeUnit.SECONDS)); // rethrows any exception, e.g. a deadlock
        }
        pool.shutdown();
        return results;
    }

    private List<String> eventTypesFor(List<EventEnvelope<OrderCreated>> events) {
        return events.stream()
                .flatMap(e -> outbox.findByMessageKey(e.orderId().toString()).stream())
                .map(OutboxEvent::getEventType).toList();
    }
}
