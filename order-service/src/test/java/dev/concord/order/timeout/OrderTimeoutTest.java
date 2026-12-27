package dev.concord.order.timeout;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.PaymentSucceeded;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
import dev.concord.order.TestcontainersConfiguration;
import dev.concord.order.application.OrderSagaService;
import dev.concord.order.application.SagaOutcome;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderLine;
import dev.concord.order.domain.OrderRepository;
import dev.concord.order.domain.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Decision D3: PENDING too long → CANCELLED (TIMEOUT) + OrderCancelled. The background checker is off; each test calls
 * the service with a chosen "now", so no test has to wait two real minutes.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.order.timeout.checker-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class OrderTimeoutTest {

    private static final Duration TIMEOUT = Duration.ofMinutes(2); // the default in application.yml

    @Autowired OrderTimeoutService timeoutService;
    @Autowired OrderSagaService saga;
    @Autowired OrderRepository orders;
    @Autowired OutboxRepository outbox;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired ObjectMapper objectMapper;

    @Test
    void orderPendingLongerThanTheTimeout_isCancelled_withTheOriginalCorrelationId() {
        Order order = pendingOrder("corr-timeout-1");

        timeoutService.cancelStuckOrders(Instant.now().plus(TIMEOUT).plusSeconds(1));

        Order reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloaded.getCancelReason()).isEqualTo(CancelReason.TIMEOUT);
        List<OutboxEvent> events = outbox.findByMessageKey(order.getId());
        assertThat(events).extracting(OutboxEvent::getEventType).containsExactly(EventTypes.ORDER_CANCELLED);
        JsonNode json = objectMapper.readTree(events.getFirst().getPayload());
        assertThat(json.get("payload").get("reason").asString()).isEqualTo("TIMEOUT");
        assertThat(json.get("correlationId").asString()).isEqualTo("corr-timeout-1");
    }

    @Test
    void youngOrdersAndFinalOrdersAreLeftAlone() {
        Order young = pendingOrder("corr-young");
        Order confirmed = pendingOrder("corr-confirmed");
        saga.onPaymentSucceeded(paymentSucceeded(confirmed));

        // "now" = one second before the young order would time out; the confirmed one is old enough but final
        timeoutService.cancelStuckOrders(young.getCreatedAt().plus(TIMEOUT).minusSeconds(1));

        assertThat(statusOf(young)).isEqualTo(OrderStatus.PENDING);
        timeoutService.cancelStuckOrders(Instant.now().plus(TIMEOUT).plusSeconds(1));
        assertThat(statusOf(confirmed)).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(outbox.findByMessageKey(confirmed.getId())).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.ORDER_CONFIRMED);
    }

    @Test
    void runningTheCheckerTwice_cancelsOnce() {
        Order order = pendingOrder("corr-twice");
        Instant late = Instant.now().plus(TIMEOUT).plusSeconds(1);

        timeoutService.cancelStuckOrders(late);
        timeoutService.cancelStuckOrders(late);

        assertThat(outbox.findByMessageKey(order.getId())).hasSize(1);
    }

    /**
     * The other side of the design's version race: PaymentSucceeded confirms the order (row locked, not committed yet)
     * while the checker decides to time it out. The checker read PENDING, its UPDATE waits, then finds a newer version
     * and fails. It must give up quietly: no exception, no OrderCancelled, order stays CONFIRMED.
     */
    @Test
    void paymentConfirmsWhileTheCheckerRuns_checkerLosesQuietly_orderStaysConfirmed() throws Exception {
        Order order = pendingOrder("corr-race");
        CompletableFuture<Integer> checker = new CompletableFuture<>();

        transactionTemplate.executeWithoutResult(status -> {
            Order mine = orders.findById(order.getId()).orElseThrow();
            mine.confirm();
            orders.flush(); // version 1, row locked until we commit
            Thread.ofPlatform().start(() -> {
                try {
                    checker.complete(timeoutService.cancelStuckOrders(Instant.now().plus(TIMEOUT).plusSeconds(1)));
                } catch (Throwable t) {
                    checker.completeExceptionally(t);
                }
            });
            sleep(1_500);
        });

        checker.get(30, TimeUnit.SECONDS); // must not throw
        assertThat(statusOf(order)).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(outbox.findByMessageKey(order.getId())).isEmpty(); // the checker's OrderCancelled rolled back
    }

    @Test
    void latePaymentAfterTimeout_isIgnored_paymentWillRefund() {
        Order order = pendingOrder("corr-late");
        timeoutService.cancelStuckOrders(Instant.now().plus(TIMEOUT).plusSeconds(1));

        assertThat(saga.onPaymentSucceeded(paymentSucceeded(order))).isEqualTo(SagaOutcome.IGNORED_FINAL);
        assertThat(statusOf(order)).isEqualTo(OrderStatus.CANCELLED);
    }

    // ---------------------------------------------------------------- helpers

    private Order pendingOrder(String correlationId) {
        return orders.save(Order.place("cust-" + UUID.randomUUID(),
                List.of(new OrderLine("p-1", "Mug", new BigDecimal("349.00"), 1)), "INR", correlationId));
    }

    private OrderStatus statusOf(Order order) {
        return orders.findById(order.getId()).orElseThrow().getStatus();
    }

    private static EventEnvelope<PaymentSucceeded> paymentSucceeded(Order order) {
        return EventEnvelope.of(EventTypes.PAYMENT_SUCCEEDED, order.getIdAsUuid(), "corr-" + UUID.randomUUID(),
                new PaymentSucceeded(UUID.randomUUID(), order.getTotalAmount()));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
