package dev.concord.order;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.PaymentFailed;
import dev.concord.events.PaymentFailed.FailureReason;
import dev.concord.events.PaymentSucceeded;
import dev.concord.events.StockRejected;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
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
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Order's saga steps against real MySQL: final states, outbox events, duplicates, late payment, version races. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.order.timeout.checker-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class OrderSagaTest {

    @Autowired OrderSagaService saga;
    @Autowired OrderRepository orders;
    @Autowired OutboxRepository outbox;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired ObjectMapper objectMapper;

    @Test
    void paymentSucceeded_confirmsTheOrder_andPublishesOrderConfirmed() {
        Order order = pendingOrder();
        EventEnvelope<PaymentSucceeded> event = paymentSucceeded(order);

        assertThat(saga.onPaymentSucceeded(event)).isEqualTo(SagaOutcome.APPLIED);

        assertThat(statusOf(order)).isEqualTo(OrderStatus.CONFIRMED);
        OutboxEvent row = newEvents(order).getFirst();
        assertThat(row.getEventType()).isEqualTo(EventTypes.ORDER_CONFIRMED);
        assertThat(row.getPayload()).contains("\"totalAmount\":2499.00");
        assertThat(objectMapper.readTree(row.getPayload()).get("correlationId").asString())
                .isEqualTo(event.correlationId());
    }

    @Test
    void paymentFailed_cancelsWithPaymentFailed_andPublishesOrderCancelled() {
        Order order = pendingOrder();

        assertThat(saga.onPaymentFailed(EventEnvelope.of(EventTypes.PAYMENT_FAILED, order.getIdAsUuid(), "corr",
                new PaymentFailed(FailureReason.INSUFFICIENT_FUNDS)))).isEqualTo(SagaOutcome.APPLIED);

        Order reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloaded.getCancelReason()).isEqualTo(CancelReason.PAYMENT_FAILED);
        OutboxEvent row = newEvents(order).getFirst();
        assertThat(row.getEventType()).isEqualTo(EventTypes.ORDER_CANCELLED);
        assertThat(objectMapper.readTree(row.getPayload()).get("payload").get("reason").asString())
                .isEqualTo("PAYMENT_FAILED");
    }

    @Test
    void stockRejected_cancelsWithOutOfStock() {
        Order order = pendingOrder();

        saga.onStockRejected(EventEnvelope.of(EventTypes.STOCK_REJECTED, order.getIdAsUuid(), "corr",
                new StockRejected("INSUFFICIENT_STOCK", List.of("p-1"))));

        Order reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloaded.getCancelReason()).isEqualTo(CancelReason.OUT_OF_STOCK);
        assertThat(newEvents(order)).extracting(OutboxEvent::getEventType).containsExactly(EventTypes.ORDER_CANCELLED);
    }

    @Test
    void samePaymentSucceededTwice_confirmsOnce_oneOrderConfirmed() {
        Order order = pendingOrder();
        EventEnvelope<PaymentSucceeded> event = paymentSucceeded(order);

        assertThat(saga.onPaymentSucceeded(event)).isEqualTo(SagaOutcome.APPLIED);
        assertThat(saga.onPaymentSucceeded(event)).isEqualTo(SagaOutcome.DUPLICATE);

        assertThat(newEvents(order)).hasSize(1);
    }

    @Test
    void latePaymentSucceeded_onCancelledOrder_isIgnored_orderStaysCancelled() {
        Order order = pendingOrder();
        saga.onStockRejected(EventEnvelope.of(EventTypes.STOCK_REJECTED, order.getIdAsUuid(), "corr",
                new StockRejected("INSUFFICIENT_STOCK", List.of("p-1"))));

        assertThat(saga.onPaymentSucceeded(paymentSucceeded(order))).isEqualTo(SagaOutcome.IGNORED_FINAL);

        assertThat(statusOf(order)).isEqualTo(OrderStatus.CANCELLED);
        assertThat(newEvents(order)).extracting(OutboxEvent::getEventType).containsExactly(EventTypes.ORDER_CANCELLED);
    }

    /**
     * The design's version race (here: someone cancels the order while PaymentSucceeded is being handled; in M4 that
     * someone is the timeout checker). The handler reads the order as PENDING, but the other transaction commits
     * CANCELLED first. Without the retry, the handler's commit fails with an optimistic-lock error; with it, the
     * handler re-reads, sees CANCELLED, and ignores the late payment.
     */
    @Test
    void concurrentCancelWinsTheVersionRace_paymentHandlerRetries_andIgnoresTheLatePayment() throws Exception {
        Order order = pendingOrder();
        CompletableFuture<SagaOutcome> handler = new CompletableFuture<>();

        transactionTemplate.executeWithoutResult(status -> {
            // The "other" transaction: cancel and flush (UPDATE … version = 1, row now locked), but don't commit yet.
            Order mine = orders.findById(order.getId()).orElseThrow();
            mine.cancel(CancelReason.TIMEOUT);
            orders.flush();

            // Meanwhile the payment handler starts: its plain SELECT still sees PENDING version 0 (consistent read,
            // no lock), and its UPDATE … WHERE version = 0 blocks on our row lock.
            Thread.ofPlatform().start(() -> {
                try {
                    handler.complete(saga.onPaymentSucceeded(paymentSucceeded(order)));
                } catch (Throwable t) {
                    handler.completeExceptionally(t);
                }
            });
            sleep(1_500);
        }); // commit: version 1, CANCELLED. The handler's UPDATE now matches 0 rows → optimistic-lock failure → retry.

        assertThat(handler.get(30, TimeUnit.SECONDS)).isEqualTo(SagaOutcome.IGNORED_FINAL);
        Order reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloaded.getCancelReason()).isEqualTo(CancelReason.TIMEOUT);
        assertThat(newEvents(order)).isEmpty(); // the losing handler's OrderConfirmed was rolled back
    }

    // ---------------------------------------------------------------- helpers

    private Order pendingOrder() {
        return orders.save(Order.place("cust-" + UUID.randomUUID(),
                List.of(new OrderLine("p-1", "Sneakers", new BigDecimal("2499.00"), 1)), "INR"));
    }

    private OrderStatus statusOf(Order order) {
        return orders.findById(order.getId()).orElseThrow().getStatus();
    }

    /** Outbox rows for this order other than OrderCreated (the tests save orders directly, so there is none). */
    private List<OutboxEvent> newEvents(Order order) {
        return outbox.findByMessageKey(order.getId());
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
