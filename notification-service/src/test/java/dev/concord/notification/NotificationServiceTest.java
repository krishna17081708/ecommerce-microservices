package dev.concord.notification;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.OrderConfirmed;
import dev.concord.notification.notification.Notification;
import dev.concord.notification.notification.NotificationRepository;
import dev.concord.notification.notification.NotificationService;
import dev.concord.notification.notification.NotificationService.Outcome;
import dev.concord.notification.notification.NotificationType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Notification's handling against real MySQL, calling {@link NotificationService} directly (as the listener does) so
 * every case is deterministic: the texts, and the M6 "done when": duplicate events produce 0 duplicate notifications.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = "spring.datasource.password=unused-replaced-by-testcontainers")
class NotificationServiceTest {

    @Autowired NotificationService service;
    @Autowired NotificationRepository notifications;
    @Autowired JdbcTemplate jdbc;

    @Test
    void orderConfirmed_storesOneConfirmationWithTheTotal() {
        EventEnvelope<OrderConfirmed> event = confirmed(UUID.randomUUID(), "cust-n1", "998.00");

        assertThat(service.handleOrderConfirmed(event)).isEqualTo(Outcome.SENT);

        Notification n = onlyNotification(event.orderId());
        assertThat(n.getType()).isEqualTo(NotificationType.ORDER_CONFIRMED);
        assertThat(n.getCustomerId()).isEqualTo("cust-n1");
        assertThat(n.getEventId()).isEqualTo(event.eventId().toString());
        assertThat(n.getMessage()).isEqualTo("Your order " + event.orderId().toString().substring(0, 8)
                + " is confirmed. Total paid: 998.00.");
    }

    @Test
    void orderCancelled_textDependsOnTheReason() {
        EventEnvelope<OrderCancelled> outOfStock = cancelled(UUID.randomUUID(), "cust-n5", CancelReason.OUT_OF_STOCK);
        EventEnvelope<OrderCancelled> paymentFailed = cancelled(UUID.randomUUID(), "cust-n5", CancelReason.PAYMENT_FAILED);
        EventEnvelope<OrderCancelled> timeout = cancelled(UUID.randomUUID(), "cust-n5", CancelReason.TIMEOUT);
        EventEnvelope<OrderCancelled> byCustomer = cancelled(UUID.randomUUID(), "cust-n5",
                CancelReason.CANCELLED_BY_CUSTOMER);

        service.handleOrderCancelled(outOfStock);
        service.handleOrderCancelled(paymentFailed);
        service.handleOrderCancelled(timeout);
        service.handleOrderCancelled(byCustomer);

        assertThat(onlyNotification(outOfStock.orderId()).getMessage())
                .endsWith("was cancelled: an item is out of stock. Nothing was charged.");
        assertThat(onlyNotification(paymentFailed.orderId()).getMessage())
                .endsWith("was cancelled: the payment did not go through. Nothing was charged.");
        // a timed-out order may have been charged by a late payment; Payment refunds it (D3), so don't promise "nothing"
        assertThat(onlyNotification(timeout.orderId()).getMessage())
                .endsWith("was cancelled: it could not be completed in time. Any amount charged will be refunded.");
        assertThat(onlyNotification(timeout.orderId()).getType()).isEqualTo(NotificationType.ORDER_CANCELLED);
        // M8.5: same caution as the timeout: a charge may have happened just before the cancel; it is refunded
        assertThat(onlyNotification(byCustomer.orderId()).getMessage())
                .endsWith("was cancelled: you cancelled it. Any amount charged will be refunded.");
    }

    /** M6 "done when", first layer: the same event delivered three times → one notification, two duplicates counted. */
    @Test
    void sameEventDeliveredThreeTimes_givesOneNotification() {
        EventEnvelope<OrderConfirmed> event = confirmed(UUID.randomUUID(), "cust-n2", "10.00");

        assertThat(service.handleOrderConfirmed(event)).isEqualTo(Outcome.SENT);
        assertThat(service.handleOrderConfirmed(event)).isEqualTo(Outcome.DUPLICATE_EVENT);
        assertThat(service.handleOrderConfirmed(event)).isEqualTo(Outcome.DUPLICATE_EVENT);

        assertThat(notifications.findByOrderId(event.orderId().toString())).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT duplicate_count FROM processed_events WHERE event_id = ?",
                Integer.class, event.eventId().toString())).isEqualTo(2);
    }

    /**
     * Second layer: a *different* OrderConfirmed for the same order (new eventId, so the inbox lets it through; only a
     * bug upstream could send it) still doesn't produce a second email.
     */
    @Test
    void secondDifferentEventOfTheSameKind_isNotSentAgain() {
        UUID orderId = UUID.randomUUID();

        assertThat(service.handleOrderConfirmed(confirmed(orderId, "cust-n3", "10.00"))).isEqualTo(Outcome.SENT);
        assertThat(service.handleOrderConfirmed(confirmed(orderId, "cust-n3", "10.00")))
                .isEqualTo(Outcome.ALREADY_NOTIFIED);

        assertThat(notifications.findByOrderId(orderId.toString())).hasSize(1);
    }

    /** Two deliveries of the same event at the same moment (e.g. during a rebalance): the inbox's primary key wins. */
    @Test
    void sameEventDeliveredConcurrently_givesOneNotification() throws Exception {
        EventEnvelope<OrderConfirmed> event = confirmed(UUID.randomUUID(), "cust-n4", "10.00");
        int deliveries = 6;
        ExecutorService pool = Executors.newFixedThreadPool(deliveries);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Outcome>> results = new ArrayList<>();
        for (int i = 0; i < deliveries; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return service.handleOrderConfirmed(event);
            }));
        }
        go.countDown();
        List<Outcome> outcomes = new ArrayList<>();
        for (Future<Outcome> f : results) {
            outcomes.add(f.get());
        }
        pool.shutdown();

        assertThat(outcomes).filteredOn(Outcome.SENT::equals).hasSize(1);
        assertThat(outcomes).filteredOn(Outcome.DUPLICATE_EVENT::equals).hasSize(deliveries - 1);
        assertThat(notifications.findByOrderId(event.orderId().toString())).hasSize(1);
    }

    // ---------------------------------------------------------------- helpers

    private Notification onlyNotification(UUID orderId) {
        List<Notification> found = notifications.findByOrderId(orderId.toString());
        assertThat(found).hasSize(1);
        return found.getFirst();
    }

    static EventEnvelope<OrderConfirmed> confirmed(UUID orderId, String customer, String total) {
        return EventEnvelope.of(EventTypes.ORDER_CONFIRMED, orderId, "corr-" + UUID.randomUUID(),
                new OrderConfirmed(customer, new BigDecimal(total)));
    }

    static EventEnvelope<OrderCancelled> cancelled(UUID orderId, String customer, CancelReason reason) {
        return EventEnvelope.of(EventTypes.ORDER_CANCELLED, orderId, "corr-" + UUID.randomUUID(),
                new OrderCancelled(customer, reason));
    }
}
