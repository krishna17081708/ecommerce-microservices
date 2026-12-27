package dev.concord.order.application;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.events.OrderLineItem;
import dev.concord.events.Topics;
import dev.concord.order.catalog.ProductCatalog;
import dev.concord.order.catalog.ProductInfo;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderLine;
import dev.concord.order.domain.OrderRepository;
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
