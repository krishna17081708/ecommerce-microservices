package dev.concord.order.timeout;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.Topics;
import dev.concord.messaging.logging.LogContext;
import dev.concord.messaging.outbox.OutboxWriter;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderRepository;
import dev.concord.order.domain.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Decision D3: an order that is still PENDING after {@code pendingTimeout} is cancelled (reason TIMEOUT), and its
 * {@code OrderCancelled} makes Inventory release the stock and Payment refund any charge (D6). This is what keeps the
 * guarantee "every order ends CONFIRMED or CANCELLED" when a service is down or an event went to a dead-letter topic.
 *
 * <p>Each order is cancelled in its own short transaction (order + outbox row together). A {@code PaymentSucceeded}
 * can be confirming the same order at that moment; {@code @Version} lets only one of the two commit:
 * <ul>
 *   <li>the checker loses → its whole transaction rolls back (no OrderCancelled), the order stays CONFIRMED;</li>
 *   <li>the payment handler loses → it retries, sees CANCELLED and ignores the payment; Payment refunds it.</li>
 * </ul>
 * The checker doesn't retry: next round it will see the order is final. Several Order instances may run the checker
 * at the same time; the same rule makes them safe (one wins per order), at the cost of some wasted work.
 */
@Service
public class OrderTimeoutService {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutService.class);

    private final OrderRepository orders;
    private final OutboxWriter outbox;
    private final TransactionTemplate transactionTemplate;
    private final OrderTimeoutProperties properties;

    public OrderTimeoutService(OrderRepository orders, OutboxWriter outbox, TransactionTemplate transactionTemplate,
                               OrderTimeoutProperties properties) {
        this.orders = orders;
        this.outbox = outbox;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
    }

    /** Cancels orders that were PENDING for longer than the timeout at {@code now}. Returns how many it cancelled. */
    public int cancelStuckOrders(Instant now) {
        Instant cutoff = now.minus(properties.pendingTimeout());
        List<String> candidates = orders.findIdsByStatusCreatedBefore(OrderStatus.PENDING, cutoff,
                Limit.of(properties.batchSize()));
        int cancelled = 0;
        for (String orderId : candidates) {
            try {
                if (Boolean.TRUE.equals(transactionTemplate.execute(status -> cancelIfStillPending(orderId, now)))) {
                    cancelled++;
                }
            } catch (OptimisticLockingFailureException e) {
                log.info("Order {} changed while timing it out (probably confirmed just now); left as it is", orderId);
            } finally {
                LogContext.clear();
            }
        }
        return cancelled;
    }

    private boolean cancelIfStillPending(String orderId, Instant now) {
        Order order = orders.findById(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.PENDING) {
            return false; // became final between the query and now
        }
        LogContext.set(order.getCorrelationId(), orderId);
        order.cancel(CancelReason.TIMEOUT);
        outbox.append(Topics.ORDER_EVENTS, EventEnvelope.of(EventTypes.ORDER_CANCELLED, order.getIdAsUuid(),
                order.getCorrelationId(), new OrderCancelled(order.getCustomerId(), CancelReason.TIMEOUT)));
        orders.flush(); // surface a version conflict here, inside the try/catch of the caller
        log.warn("Order {} CANCELLED (TIMEOUT): still PENDING after {} s", orderId,
                Duration.between(order.getCreatedAt(), now).toSeconds());
        return true;
    }
}
