package dev.concord.payment;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderCancelled.CancelReason;
import dev.concord.events.StockReserved;
import dev.concord.messaging.outbox.OutboxEvent;
import dev.concord.messaging.outbox.OutboxRepository;
import dev.concord.payment.balance.CustomerBalance;
import dev.concord.payment.balance.CustomerBalanceRepository;
import dev.concord.payment.payment.Payment;
import dev.concord.payment.payment.PaymentRepository;
import dev.concord.payment.payment.PaymentService;
import dev.concord.payment.payment.PaymentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Payment's saga steps against real MySQL: charge, fail, refund, cancellation marker, duplicates and races.
 * Calls {@link PaymentService} directly (as the Kafka listener does), so each case is deterministic.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class PaymentSagaTest {

    @Autowired PaymentService paymentService;
    @Autowired CustomerBalanceRepository balances;
    @Autowired PaymentRepository payments;
    @Autowired OutboxRepository outbox;
    @Autowired ObjectMapper objectMapper;
    @Autowired WebApplicationContext context;

    @Test
    void enoughMoney_isCharged_andPaymentSucceededCarriesTheExactAmount() {
        String customer = customerWith("5000.00");
        EventEnvelope<StockReserved> event = stockReserved(customer, "3998.00");

        assertThat(paymentService.handleStockReserved(event)).isEqualTo(PaymentStatus.CHARGED);

        assertThat(balanceOf(customer)).isEqualByComparingTo("1002.00");
        Payment payment = payments.findById(event.orderId().toString()).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CHARGED);
        OutboxEvent row = onlyOutboxRow(event.orderId());
        assertThat(row.getEventType()).isEqualTo(EventTypes.PAYMENT_SUCCEEDED);
        assertThat(row.getPayload()).contains("\"amount\":3998.00"); // exact, not 3998.0
        JsonNode json = objectMapper.readTree(row.getPayload());
        assertThat(json.get("payload").get("paymentId").asString()).isEqualTo(payment.getPaymentId().toString());
        assertThat(json.get("correlationId").asString()).isEqualTo(event.correlationId());
    }

    @Test
    void notEnoughMoney_failsWithInsufficientFunds_andTakesNothing() {
        String customer = customerWith("100.00");
        EventEnvelope<StockReserved> event = stockReserved(customer, "100.01");

        assertThat(paymentService.handleStockReserved(event)).isEqualTo(PaymentStatus.FAILED);

        assertThat(balanceOf(customer)).isEqualByComparingTo("100.00");
        OutboxEvent row = onlyOutboxRow(event.orderId());
        assertThat(row.getEventType()).isEqualTo(EventTypes.PAYMENT_FAILED);
        assertThat(objectMapper.readTree(row.getPayload()).get("payload").get("reason").asString())
                .isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void unknownCustomer_failsWithUnknownCustomer() {
        EventEnvelope<StockReserved> event = stockReserved("nobody-" + UUID.randomUUID(), "10.00");

        assertThat(paymentService.handleStockReserved(event)).isEqualTo(PaymentStatus.FAILED);

        assertThat(objectMapper.readTree(onlyOutboxRow(event.orderId()).getPayload()).get("payload").get("reason")
                .asString()).isEqualTo("UNKNOWN_CUSTOMER");
    }

    @Test
    void sameStockReservedTwice_chargesOnce() {
        String customer = customerWith("1000.00");
        EventEnvelope<StockReserved> event = stockReserved(customer, "300.00");

        assertThat(paymentService.handleStockReserved(event)).isEqualTo(PaymentStatus.CHARGED);
        assertThat(paymentService.handleStockReserved(event)).isNull();

        assertThat(balanceOf(customer)).isEqualByComparingTo("700.00");
        assertThat(outbox.findByMessageKey(event.orderId().toString())).hasSize(1);
    }

    @Test
    void cancelAfterCharge_refunds_andPublishesPaymentRefunded() {
        String customer = customerWith("1000.00");
        EventEnvelope<StockReserved> reserved = stockReserved(customer, "250.00");
        paymentService.handleStockReserved(reserved);
        assertThat(balanceOf(customer)).isEqualByComparingTo("750.00");

        EventEnvelope<OrderCancelled> cancelled = orderCancelled(reserved.orderId(), customer);
        assertThat(paymentService.handleOrderCancelled(cancelled)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(paymentService.handleOrderCancelled(cancelled)).isNull(); // duplicate: no second refund

        assertThat(balanceOf(customer)).isEqualByComparingTo("1000.00");
        assertThat(payments.findById(reserved.orderId().toString()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.REFUNDED);
        assertThat(outbox.findByMessageKey(reserved.orderId().toString())).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.PAYMENT_SUCCEEDED, EventTypes.PAYMENT_REFUNDED);
    }

    @Test
    void cancelBeforeStockReserved_leavesMarker_andTheLaterChargeNeverHappens() {
        String customer = customerWith("1000.00");
        UUID orderId = UUID.randomUUID();

        assertThat(paymentService.handleOrderCancelled(orderCancelled(orderId, customer)))
                .isEqualTo(PaymentStatus.CANCELLED_BEFORE_CHARGE);
        assertThat(paymentService.handleStockReserved(stockReserved(orderId, customer, "400.00"))).isNull();

        assertThat(balanceOf(customer)).isEqualByComparingTo("1000.00");
        assertThat(payments.findById(orderId.toString()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.CANCELLED_BEFORE_CHARGE);
        assertThat(outbox.findByMessageKey(orderId.toString())).isEmpty();
    }

    @Test
    void cancelAfterFailedPayment_refundsNothing() {
        String customer = customerWith("10.00");
        EventEnvelope<StockReserved> reserved = stockReserved(customer, "50.00");
        paymentService.handleStockReserved(reserved);

        assertThat(paymentService.handleOrderCancelled(orderCancelled(reserved.orderId(), customer))).isNull();

        assertThat(balanceOf(customer)).isEqualByComparingTo("10.00");
        assertThat(outbox.findByMessageKey(reserved.orderId().toString())).extracting(OutboxEvent::getEventType)
                .containsExactly(EventTypes.PAYMENT_FAILED);
    }

    @Test
    void twentyConcurrentCharges_onABalanceForTen_exactlyTenSucceed_neverNegative() throws Exception {
        String customer = customerWith("1000.00");
        List<Callable<PaymentStatus>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            EventEnvelope<StockReserved> event = stockReserved(customer, "100.00");
            calls.add(() -> paymentService.handleStockReserved(event));
        }

        List<PaymentStatus> results = runConcurrently(calls, 16);

        assertThat(results).filteredOn(s -> s == PaymentStatus.CHARGED).hasSize(10);
        assertThat(results).filteredOn(s -> s == PaymentStatus.FAILED).hasSize(10);
        assertThat(balanceOf(customer)).isEqualByComparingTo("0.00");
    }

    /**
     * The design's race: StockReserved (inventory.events) and OrderCancelled (order.events) for the same order are
     * handled at the same moment on two threads. Whatever the interleaving, the customer must end with their money:
     * either charged-then-refunded, or never charged (marker). A loser that hits a duplicate key or deadlock is
     * retried, as the Kafka error handler would do.
     */
    @Test
    void chargeAndCancelRacingForTheSameOrder_customerAlwaysEndsWithTheirMoney() throws Exception {
        String customer = customerWith("10000.00");
        List<UUID> orderIds = new ArrayList<>();
        List<Callable<PaymentStatus>> calls = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            UUID orderId = UUID.randomUUID();
            orderIds.add(orderId);
            EventEnvelope<StockReserved> reserved = stockReserved(orderId, customer, "100.00");
            EventEnvelope<OrderCancelled> cancelled = orderCancelled(orderId, customer);
            calls.add(() -> withRetry(() -> paymentService.handleStockReserved(reserved)));
            calls.add(() -> withRetry(() -> paymentService.handleOrderCancelled(cancelled)));
        }

        runConcurrently(calls, 16);

        assertThat(balanceOf(customer)).isEqualByComparingTo("10000.00");
        for (UUID orderId : orderIds) {
            PaymentStatus status = payments.findById(orderId.toString()).orElseThrow().getStatus();
            assertThat(status).isIn(PaymentStatus.REFUNDED, PaymentStatus.CANCELLED_BEFORE_CHARGE);
            List<String> events = outbox.findByMessageKey(orderId.toString()).stream()
                    .map(OutboxEvent::getEventType).toList();
            if (status == PaymentStatus.REFUNDED) {
                assertThat(events).containsExactly(EventTypes.PAYMENT_SUCCEEDED, EventTypes.PAYMENT_REFUNDED);
            } else {
                assertThat(events).isEmpty();
            }
        }
    }

    @Test
    void balanceAndPaymentEndpoints() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        // cust-alice comes from the demo seed (db/seed)
        mvc.perform(get("/balances/cust-alice")).andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("INR"));
        mvc.perform(get("/balances/nobody")).andExpect(status().isNotFound());

        String customer = customerWith("500.00");
        EventEnvelope<StockReserved> event = stockReserved(customer, "120.00");
        paymentService.handleStockReserved(event);
        mvc.perform(get("/payments/" + event.orderId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CHARGED"))
                .andExpect(jsonPath("$.amount").value(120.0));

        // M7: /wallet is the caller's own balance, by the X-Customer-Id the gateway sets
        mvc.perform(get("/wallet").header("X-Customer-Id", customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").value(customer))
                .andExpect(jsonPath("$.balance").value(380.0));
        mvc.perform(get("/wallet").header("X-Customer-Id", "nobody")).andExpect(status().isNotFound());
        mvc.perform(get("/wallet")).andExpect(status().isBadRequest());

        // M9 admin views: the wallet reconciles on Payment's own data (opened with 500, holds 380, charged 120)
        mvc.perform(get("/admin/wallets")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.customerId == '" + customer + "')].openingBalance").value(500.0))
                .andExpect(jsonPath("$[?(@.customerId == '" + customer + "')].charged").value(120.0))
                .andExpect(jsonPath("$[?(@.customerId == '" + customer + "')].reconciles").value(true));
        mvc.perform(get("/admin/payments")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[?(@.orderId == '" + event.orderId() + "')].status").value("CHARGED"));
    }

    // ---------------------------------------------------------------- helpers

    private String customerWith(String balance) {
        String id = "cust-" + UUID.randomUUID();
        balances.save(new CustomerBalance(id, new BigDecimal(balance), "INR"));
        return id;
    }

    private BigDecimal balanceOf(String customer) {
        return balances.findById(customer).orElseThrow().getBalance();
    }

    private static EventEnvelope<StockReserved> stockReserved(String customer, String amount) {
        return stockReserved(UUID.randomUUID(), customer, amount);
    }

    private static EventEnvelope<StockReserved> stockReserved(UUID orderId, String customer, String amount) {
        return EventEnvelope.of(EventTypes.STOCK_RESERVED, orderId, "corr-" + UUID.randomUUID(),
                new StockReserved(customer, new BigDecimal(amount), "INR"));
    }

    private static EventEnvelope<OrderCancelled> orderCancelled(UUID orderId, String customer) {
        return EventEnvelope.of(EventTypes.ORDER_CANCELLED, orderId, "corr-" + UUID.randomUUID(),
                new OrderCancelled(customer, CancelReason.PAYMENT_FAILED));
    }

    private OutboxEvent onlyOutboxRow(UUID orderId) {
        List<OutboxEvent> rows = outbox.findByMessageKey(orderId.toString());
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    /** What the Kafka error handler does for us in production: run the whole handler again after a failure. */
    private static PaymentStatus withRetry(Callable<PaymentStatus> call) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return call.call();
            } catch (RuntimeException e) {
                if (attempt >= 5) {
                    throw e;
                }
                Thread.sleep(20L * attempt);
            }
        }
    }

    private static List<PaymentStatus> runConcurrently(List<Callable<PaymentStatus>> calls, int threads)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PaymentStatus>> futures = new ArrayList<>();
        for (Callable<PaymentStatus> call : calls) {
            futures.add(pool.submit(() -> {
                start.await();
                return call.call();
            }));
        }
        start.countDown();
        List<PaymentStatus> results = new ArrayList<>();
        for (Future<PaymentStatus> f : futures) {
            results.add(f.get(60, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return results;
    }
}
