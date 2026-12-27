package dev.concord.order.application;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.OrderConfirmed;
import dev.concord.events.Topics;
import dev.concord.messaging.inbox.ProcessedEvents;
import dev.concord.messaging.outbox.OutboxWriter;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderRepository;
import dev.concord.order.domain.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Order's side of the saga: turns the other services' outcomes into the final order state.
 *
 * <pre>
 * StockRejected    → CANCELLED (OUT_OF_STOCK)   + OrderCancelled
 * PaymentFailed    → CANCELLED (PAYMENT_FAILED) + OrderCancelled
 * PaymentSucceeded → CONFIRMED                  + OrderConfirmed
 * </pre>
 *
 * Each event is handled in ONE local transaction: record the event id, change the order, write the outbox row.
 *
 * <p><b>Optimistic-lock retry.</b> {@code orders.version} ({@code @Version}) makes a commit fail if another
 * transaction changed the same order since we read it (in M4 the timeout checker can cancel an order at the same
 * moment a payment confirms it). The losing transaction rolls back completely (including its processed-events row),
 * so it is safe to simply run it again: the retry reads the new state, finds the order already final, and ignores
 * the event. A few immediate retries are enough because the winner has already committed; if they all fail, the
 * exception goes to the Kafka error handler, which retries with backoff.
 */
@Service
public class OrderSagaService {

    private static final Logger log = LoggerFactory.getLogger(OrderSagaService.class);
    static final int MAX_ATTEMPTS = 3;

    private final OrderRepository orders;
    private final ProcessedEvents processedEvents;
    private final OutboxWriter outbox;
    private final TransactionTemplate transactionTemplate;

    public OrderSagaService(OrderRepository orders, ProcessedEvents processedEvents, OutboxWriter outbox,
                            TransactionTemplate transactionTemplate) {
        this.orders = orders;
        this.processedEvents = processedEvents;
        this.outbox = outbox;
        this.transactionTemplate = transactionTemplate;
    }

    public SagaOutcome onStockRejected(EventEnvelope<?> event) {
        return handle(event, order -> cancel(order, CancelReason.OUT_OF_STOCK, event));
    }

    public SagaOutcome onPaymentFailed(EventEnvelope<?> event) {
        return handle(event, order -> cancel(order, CancelReason.PAYMENT_FAILED, event));
    }

    public SagaOutcome onPaymentSucceeded(EventEnvelope<?> event) {
        return handle(event, order -> {
            order.confirm();
            outbox.append(Topics.ORDER_EVENTS, EventEnvelope.of(EventTypes.ORDER_CONFIRMED, order.getIdAsUuid(),
                    event.correlationId(), new OrderConfirmed(order.getCustomerId(), order.getTotalAmount())));
            log.info("Order {} CONFIRMED", order.getId());
        });
    }

    private void cancel(Order order, CancelReason reason, EventEnvelope<?> event) {
        order.cancel(reason);
        outbox.append(Topics.ORDER_EVENTS, EventEnvelope.of(EventTypes.ORDER_CANCELLED, order.getIdAsUuid(),
                event.correlationId(), new OrderCancelled(order.getCustomerId(), reason)));
        log.info("Order {} CANCELLED ({})", order.getId(), reason);
    }

    /** Runs one saga step in a transaction, retrying on an optimistic-lock conflict. */
    private SagaOutcome handle(EventEnvelope<?> event, Consumer<Order> change) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> handleOnce(event, change));
            } catch (OptimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                log.info("Order {} was changed concurrently while handling {}; retrying (attempt {})",
                        event.orderId(), event.eventType(), attempt + 1);
            }
        }
    }

    private SagaOutcome handleOnce(EventEnvelope<?> event, Consumer<Order> change) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return SagaOutcome.DUPLICATE;
        }
        UUID orderId = event.orderId();
        Optional<Order> found = orders.findById(orderId.toString());
        if (found.isEmpty()) {
            log.error("{} for unknown order {} ignored", event.eventType(), orderId);
            return SagaOutcome.UNKNOWN_ORDER;
        }
        Order order = found.get();
        if (order.getStatus().isFinal()) {
            if (order.getStatus() == OrderStatus.CANCELLED && EventTypes.PAYMENT_SUCCEEDED.equals(event.eventType())) {
                // The design's late-payment case: the order stays CANCELLED. Payment saw (or will see) our
                // OrderCancelled and refunds the charge, so no money is lost.
                log.warn("Late PaymentSucceeded for CANCELLED order {} ignored; Payment refunds it", orderId);
            } else {
                log.info("{} for order {} ignored: already {}", event.eventType(), orderId, order.getStatus());
            }
            return SagaOutcome.IGNORED_FINAL;
        }
        change.accept(order);
        // Flush now so a version conflict surfaces here, inside the retry loop, with a clear exception.
        orders.flush();
        return SagaOutcome.APPLIED;
    }
}
