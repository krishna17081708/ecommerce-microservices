package dev.concord.order.application;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.OrderCreated;
import dev.concord.events.OrderLineItem;
import dev.concord.events.Topics;
import dev.concord.order.catalog.ProductCatalog;
import dev.concord.order.catalog.ProductInfo;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderLine;
import dev.concord.order.domain.OrderRepository;
import dev.concord.order.domain.OrderStatus;
import dev.concord.messaging.logging.LogContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import dev.concord.messaging.outbox.OutboxWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    /** Attempts when a Kafka handler changes the same order at the same moment (see {@link #cancelForCustomer}). */
    static final int CANCEL_ATTEMPTS = 3;

    private final ProductCatalog productCatalog;
    private final OrderRepository orderRepository;
    private final OutboxWriter outboxWriter;
    private final TransactionTemplate transactionTemplate;

    public OrderService(ProductCatalog productCatalog, OrderRepository orderRepository, OutboxWriter outboxWriter,
                        TransactionTemplate transactionTemplate) {
        this.productCatalog = productCatalog;
        this.orderRepository = orderRepository;
        this.outboxWriter = outboxWriter;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Places an order in two phases.
     *
     * <ol>
     *   <li><b>Outside any transaction:</b> ask Inventory for names and prices. A network call inside a transaction
     *       would hold a database connection (and possibly locks) for as long as Inventory takes to answer.</li>
     *   <li><b>One local transaction:</b> save the PENDING order and its {@code OrderCreated} outbox row. Both commit
     *       or neither does, so an order can never exist without its event (or the reverse).</li>
     * </ol>
     */
    public Order placeOrder(String customerId, List<RequestedItem> items, String correlationId) {
        PricedLines priced = priceLines(items);
        List<OrderLine> lines = priced.lines();
        String currency = priced.currency();

        return transactionTemplate.execute(status -> {
            Order order = orderRepository.save(Order.place(customerId, lines, currency, correlationId));
            outboxWriter.append(Topics.ORDER_EVENTS, EventEnvelope.of(
                    EventTypes.ORDER_CREATED,
                    order.getIdAsUuid(),
                    correlationId,
                    new OrderCreated(customerId, toEventItems(order), order.getTotalAmount(), currency)));
            return order;
        });
    }

    /** Returns the order only if it belongs to this customer; someone else's order looks like "not found". */
    public Optional<Order> findForCustomer(String orderId, String customerId) {
        return orderRepository.findById(orderId).filter(order -> order.getCustomerId().equals(customerId));
    }

    /** The customer's own orders, newest first (M7: the only list there is, so nobody can list other people's). */
    @Transactional(readOnly = true)
    public List<Order> listForCustomer(String customerId, int limit) {
        return orderRepository.findByCustomerIdOrderByCreatedAtDesc(customerId, Limit.of(limit));
    }

    /**
     * M8.5: the customer cancels their own order while it is still PENDING.
     *
     * <p>It reuses the saga's single compensation trigger (decision D6): the order becomes CANCELLED with reason
     * {@code CANCELLED_BY_CUSTOMER}, and one {@code OrderCancelled} outbox row is written in the same transaction.
     * Inventory then releases any held stock and Payment refunds any charge, or remembers not to charge at all if
     * the cancel arrives first. No new event type and no new handler code in those services.
     *
     * <ul>
     *   <li>not found, or another customer's order: empty (the API answers 404, so ids can't be probed);</li>
     *   <li>already cancelled by the customer: returned unchanged, no second event (a retried click is safe);</li>
     *   <li>CONFIRMED, or cancelled for another reason: {@link OrderNotCancellableException} (409).</li>
     * </ul>
     *
     * <p>A {@code PaymentSucceeded} may be confirming the same order at that moment. {@code @Version} lets only one
     * commit. If the cancel loses, it retries, reads the new status and answers 409 (the order is CONFIRMED). If the
     * payment handler loses, it retries, sees CANCELLED, ignores the payment, and Payment refunds it.
     */
    public Optional<Order> cancelForCustomer(String orderId, String customerId) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> cancelOnce(orderId, customerId));
            } catch (OptimisticLockingFailureException e) {
                if (attempt >= CANCEL_ATTEMPTS) {
                    throw e;
                }
                log.info("Order {} changed while the customer was cancelling it; retrying (attempt {})",
                        orderId, attempt + 1);
            }
        }
    }

    private Optional<Order> cancelOnce(String orderId, String customerId) {
        Optional<Order> found = orderRepository.findById(orderId)
                .filter(order -> order.getCustomerId().equals(customerId));
        if (found.isEmpty()) {
            return found;
        }
        Order order = found.get();
        // log under the order's own trace id; the HTTP filter clears the context when the request ends
        LogContext.set(order.getCorrelationId(), orderId);
        if (order.getStatus() == OrderStatus.CANCELLED && order.getCancelReason() == CancelReason.CANCELLED_BY_CUSTOMER) {
            return found; // a repeated request: already done, nothing new to publish
        }
        if (order.getStatus() != OrderStatus.PENDING) {
            throw new OrderNotCancellableException(orderId, order.getStatus());
        }
        order.cancel(CancelReason.CANCELLED_BY_CUSTOMER);
        outboxWriter.append(Topics.ORDER_EVENTS, EventEnvelope.of(EventTypes.ORDER_CANCELLED, order.getIdAsUuid(),
                order.getCorrelationId(), new OrderCancelled(order.getCustomerId(), CancelReason.CANCELLED_BY_CUSTOMER)));
        orderRepository.flush(); // surface a version conflict here, inside the retry loop
        order.getLines().size(); // load the lines while the session is open, for the response
        log.info("Order {} CANCELLED (CANCELLED_BY_CUSTOMER) at the customer's request", orderId);
        return found;
    }

    /** Prices every line from ONE catalogue lookup, and checks the order uses a single currency. */
    private PricedLines priceLines(List<RequestedItem> items) {
        Set<String> seen = new HashSet<>();
        for (RequestedItem item : items) {
            if (!seen.add(item.productId())) {
                throw new InvalidOrderException("Product " + item.productId() + " appears more than once");
            }
        }
        Map<String, ProductInfo> products = productCatalog.findByIds(seen);
        List<String> unknown = items.stream().map(RequestedItem::productId)
                .filter(id -> !products.containsKey(id)).toList();
        if (!unknown.isEmpty()) {
            throw new UnknownProductException(unknown);
        }
        Set<String> currencies = new HashSet<>();
        List<OrderLine> lines = items.stream().map(item -> {
            ProductInfo product = products.get(item.productId());
            currencies.add(product.currency());
            return new OrderLine(product.id(), product.name(), product.price(), item.quantity());
        }).toList();
        if (currencies.size() != 1) {
            throw new InvalidOrderException("All products in one order must use the same currency");
        }
        return new PricedLines(lines, currencies.iterator().next());
    }

    private record PricedLines(List<OrderLine> lines, String currency) {
    }

    private static List<OrderLineItem> toEventItems(Order order) {
        return order.getLines().stream()
                .map(line -> new OrderLineItem(line.getProductId(), line.getQuantity(), line.getUnitPrice()))
                .toList();
    }
}
