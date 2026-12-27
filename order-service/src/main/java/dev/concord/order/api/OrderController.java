package dev.concord.order.api;

import dev.concord.order.application.OrderService;
import dev.concord.order.application.RequestedItem;
import dev.concord.order.domain.Order;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * Order API.
 *
 * <p>{@code X-Customer-Id} identifies the customer until M7, when the gateway will set it from a verified login
 * token (decision D9). {@code X-Correlation-Id} is optional: if the caller doesn't send one we create it, store it in
 * every event, and return it, so one request can be traced across all services.
 */
@RestController
@RequestMapping("/orders")
public class OrderController {

    static final String CUSTOMER_HEADER = "X-Customer-Id";

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    /**
     * Returns 201 immediately with status PENDING. The final status (CONFIRMED or CANCELLED) arrives later, after
     * Inventory and Payment react to the event: the client polls GET /orders/{id} to see it.
     */
    @PostMapping
    public ResponseEntity<OrderResponse> create(@RequestHeader(CUSTOMER_HEADER) String customerId,
                                                @RequestAttribute(CorrelationIdFilter.ATTRIBUTE) String correlationId,
                                                @Valid @RequestBody CreateOrderRequest request) {
        Order order = orderService.placeOrder(
                requireCustomer(customerId),
                request.items().stream().map(i -> new RequestedItem(i.productId(), i.quantity())).toList(),
                correlationId);
        // the filter already put X-Correlation-Id on the response
        return ResponseEntity.created(URI.create("/orders/" + order.getId())).body(OrderResponse.from(order));
    }

    /** {@code GET /orders?limit=20}: the caller's own orders, newest first (for "my orders" in the UI). */
    @GetMapping
    public List<OrderResponse> mine(@RequestHeader(CUSTOMER_HEADER) String customerId,
                                    @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be 1-100");
        }
        return orderService.listForCustomer(requireCustomer(customerId), limit).stream()
                .map(OrderResponse::from).toList();
    }

    @GetMapping("/{orderId}")
    public OrderResponse get(@RequestHeader(CUSTOMER_HEADER) String customerId, @PathVariable String orderId) {
        return orderService.findForCustomer(orderId, requireCustomer(customerId))
                .map(OrderResponse::from)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    /**
     * {@code POST /orders/{id}/cancel} (M8.5): cancels the caller's own order while it is PENDING. 200 with the
     * order (also when it was already cancelled by them), 404 for an unknown or someone else's order, 409 once the
     * order is final.
     */
    @PostMapping("/{orderId}/cancel")
    public OrderResponse cancel(@RequestHeader(CUSTOMER_HEADER) String customerId, @PathVariable String orderId) {
        return orderService.cancelForCustomer(orderId, requireCustomer(customerId))
                .map(OrderResponse::from)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    private static String requireCustomer(String customerId) {
        if (customerId.isBlank() || customerId.length() > 64) {
            throw new IllegalArgumentException(CUSTOMER_HEADER + " must be 1-64 characters");
        }
        return customerId;
    }
}
