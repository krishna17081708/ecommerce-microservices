package dev.concord.order;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.PaymentSucceeded;
import dev.concord.events.Topics;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
import dev.concord.order.api.CorrelationIdFilter;
import dev.concord.order.application.OrderNotCancellableException;
import dev.concord.order.application.OrderSagaService;
import dev.concord.order.application.OrderService;
import dev.concord.order.application.SagaOutcome;
import dev.concord.order.domain.Order;
import dev.concord.order.domain.OrderLine;
import dev.concord.order.domain.OrderRepository;
import dev.concord.order.domain.OrderStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M8.5: the customer cancels a PENDING order. Real MySQL (Testcontainers); the outbox poller is off, so the
 * OrderCancelled row can be inspected before anything is published.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.order.timeout.checker-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class OrderCancelTest {

    @Autowired WebApplicationContext context;
    @Autowired CorrelationIdFilter correlationIdFilter;
    @Autowired OrderService orderService;
    @Autowired OrderSagaService saga;
    @Autowired OrderRepository orders;
    @Autowired OutboxRepository outbox;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired ObjectMapper objectMapper;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationIdFilter).build();
    }

    @Test
    void cancellingAPendingOrder_cancelsIt_andWritesOneOrderCancelled_withTheOrdersOwnCorrelationId() throws Exception {
        Order order = pendingOrder("corr-placed-1");

        mvc.perform(post("/orders/{id}/cancel", order.getId()).header("X-Customer-Id", order.getCustomerId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelReason").value("CANCELLED_BY_CUSTOMER"))
                .andExpect(jsonPath("$.items[0].productId").value("p-1"));

        Order reloaded = orders.findById(order.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloaded.getCancelReason()).isEqualTo(CancelReason.CANCELLED_BY_CUSTOMER);

        List<OutboxEvent> rows = outbox.findByMessageKey(order.getId());
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getTopic()).isEqualTo(Topics.ORDER_EVENTS);
        assertThat(rows.getFirst().getEventType()).isEqualTo(EventTypes.ORDER_CANCELLED);
        JsonNode envelope = objectMapper.readTree(rows.getFirst().getPayload());
        assertThat(envelope.get("payload").get("reason").asString()).isEqualTo("CANCELLED_BY_CUSTOMER");
        assertThat(envelope.get("payload").get("customerId").asString()).isEqualTo(order.getCustomerId());
        // the cancel joins the order's original trace, not the new request's id
        assertThat(envelope.get("correlationId").asString()).isEqualTo("corr-placed-1");

        // M9 admin views (no X-Customer-Id: only the gateway's admin route reaches these)
        mvc.perform(get("/admin/orders/{id}", order.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelReason").value("CANCELLED_BY_CUSTOMER"))
                .andExpect(jsonPath("$.correlationId").value("corr-placed-1"))
                .andExpect(jsonPath("$.items[0].productId").value("p-1"));
        mvc.perform(get("/admin/orders").param("status", "CANCELLED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[?(@.orderId == '" + order.getId() + "')].status").value("CANCELLED"));
        mvc.perform(get("/admin/orders/summary")).andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledByReason.CANCELLED_BY_CUSTOMER").isNumber());
        mvc.perform(get("/admin/orders/{id}", UUID.randomUUID().toString())).andExpect(status().isNotFound());
    }

    @Test
    void cancellingTwice_answers200Both_times_butPublishesOnlyOneEvent() throws Exception {
        Order order = pendingOrder("corr-twice");

        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/orders/{id}/cancel", order.getId()).header("X-Customer-Id", order.getCustomerId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.cancelReason").value("CANCELLED_BY_CUSTOMER"));
        }

        assertThat(outbox.findByMessageKey(order.getId())).hasSize(1);
    }

    @Test
    void someoneElsesOrder_orAnUnknownOne_is404_andNothingChanges() throws Exception {
        Order order = pendingOrder("corr-other");

        mvc.perform(post("/orders/{id}/cancel", order.getId()).header("X-Customer-Id", "cust-intruder"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/orders/{id}/cancel", UUID.randomUUID().toString()).header("X-Customer-Id", "cust-x"))
                .andExpect(status().isNotFound());

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(outbox.findByMessageKey(order.getId())).isEmpty();
    }

    @Test
    void aConfirmedOrder_is409_withItsStatus_andNoEvent() throws Exception {
        Order order = pendingOrder("corr-confirmed");
        assertThat(saga.onPaymentSucceeded(paymentSucceeded(order))).isEqualTo(SagaOutcome.APPLIED);
        int before = outbox.findByMessageKey(order.getId()).size(); // the OrderConfirmed row

        mvc.perform(post("/orders/{id}/cancel", order.getId()).header("X-Customer-Id", order.getCustomerId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.orderStatus").value("CONFIRMED"));

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(outbox.findByMessageKey(order.getId())).hasSize(before);
    }

    @Test
    void anOrderCancelledForAnotherReason_is409_soTheReasonIsNeverRewritten() {
        Order order = pendingOrder("corr-timeout");
        transactionTemplate.executeWithoutResult(s -> {
            orders.findById(order.getId()).orElseThrow().cancel(CancelReason.TIMEOUT);
        });

        assertThatThrownBy(() -> orderService.cancelForCustomer(order.getId(), order.getCustomerId()))
                .isInstanceOf(OrderNotCancellableException.class);
        assertThat(orders.findById(order.getId()).orElseThrow().getCancelReason()).isEqualTo(CancelReason.TIMEOUT);
    }

    @Test
    void cancelFirst_thenALatePaymentSucceeded_isIgnored_orderStaysCancelled() {
        Order order = pendingOrder("corr-late-pay");
        orderService.cancelForCustomer(order.getId(), order.getCustomerId());

        assertThat(saga.onPaymentSucceeded(paymentSucceeded(order))).isEqualTo(SagaOutcome.IGNORED_FINAL);

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(outbox.findByMessageKey(order.getId())).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.ORDER_CANCELLED); // no OrderConfirmed; Payment refunds the charge
    }

    /**
     * The race from the other side: PaymentSucceeded is confirming the order at the moment the customer clicks
     * Cancel. The cancel reads PENDING (version 0) and its UPDATE waits on the confirm's row lock. When the confirm
     * commits (version 1), the cancel's UPDATE … WHERE version = 0 matches nothing → optimistic-lock failure →
     * retry → it now reads CONFIRMED and answers "not cancellable". No OrderCancelled is ever written.
     */
    @Test
    void paymentWinsTheVersionRace_cancelRetries_andIsRefused() throws Exception {
        Order order = pendingOrder("corr-race");
        CompletableFuture<Object> cancel = new CompletableFuture<>();

        transactionTemplate.executeWithoutResult(status -> {
            Order mine = orders.findById(order.getId()).orElseThrow();
            mine.confirm();
            orders.flush(); // row locked at version 1, not committed yet

            Thread.ofPlatform().start(() -> {
                try {
                    cancel.complete(orderService.cancelForCustomer(order.getId(), order.getCustomerId()));
                } catch (Throwable t) {
                    cancel.completeExceptionally(t);
                }
            });
            sleep(1_500);
        });

        assertThatThrownBy(() -> cancel.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(OrderNotCancellableException.class);
        assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(outbox.findByMessageKey(order.getId())).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private Order pendingOrder(String correlationId) {
        return orders.save(Order.place("cust-" + UUID.randomUUID(),
                List.of(new OrderLine("p-1", "Sneakers", new BigDecimal("2499.00"), 1)), "INR", correlationId));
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
