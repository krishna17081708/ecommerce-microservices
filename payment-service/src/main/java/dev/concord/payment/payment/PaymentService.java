package dev.concord.payment.payment;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.PaymentFailed;
import dev.concord.events.PaymentFailed.FailureReason;
import dev.concord.events.PaymentRefunded;
import dev.concord.events.PaymentSucceeded;
import dev.concord.events.StockReserved;
import dev.concord.events.Topics;
import dev.concord.messaging.inbox.ProcessedEvents;
import dev.concord.messaging.outbox.OutboxWriter;
import dev.concord.payment.balance.CustomerBalanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/**
 * Payment's two saga steps. Each runs in ONE local transaction: record the event id, change balances/payments, write
 * the outcome event to the outbox. A crash before commit undoes all of it and Kafka redelivers the event.
 *
 * <p>{@code StockReserved} and {@code OrderCancelled} come from different topics, so for the same order they can be
 * handled at the same moment on different threads, in either order. The {@code payments} primary key (order id) is
 * what keeps that safe:
 * <ul>
 *   <li>charge first, cancel second → the cancel finds CHARGED and refunds;</li>
 *   <li>cancel first, charge second → the cancel leaves a CANCELLED_BEFORE_CHARGE marker and the charge skips;</li>
 *   <li>truly simultaneous → one of the two inserts of a {@code payments} row fails with a duplicate key (or waits on
 *       the cancel's lock), its whole transaction rolls back (the balance change too), and the Kafka retry runs it
 *       again, now landing in one of the two cases above.</li>
 * </ul>
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final CustomerBalanceRepository balances;
    private final PaymentRepository payments;
    private final ProcessedEvents processedEvents;
    private final OutboxWriter outbox;

    public PaymentService(CustomerBalanceRepository balances, PaymentRepository payments,
                          ProcessedEvents processedEvents, OutboxWriter outbox) {
        this.balances = balances;
        this.payments = payments;
        this.processedEvents = processedEvents;
        this.outbox = outbox;
    }

    /** Charge the customer for reserved stock. Returns the new payment status, or null if nothing was done. */
    @Transactional
    public PaymentStatus handleStockReserved(EventEnvelope<StockReserved> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return null;
        }
        String orderId = event.orderId().toString();
        Optional<Payment> existing = payments.findById(orderId);
        if (existing.isPresent()) {
            // Usually the cancellation marker: the order was cancelled before its stock was reserved. Never charge it.
            log.info("Order {} already has payment status {}; not charging", orderId, existing.get().getStatus());
            return null;
        }
        StockReserved reserved = event.payload();
        BigDecimal amount = reserved.totalAmount();
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("StockReserved " + event.eventId() + " has no positive amount");
        }

        if (balances.tryCharge(reserved.customerId(), amount, Instant.now()) == 1) {
            Payment payment = payments.save(Payment.charged(orderId, reserved.customerId(), amount, reserved.currency()));
            outbox.append(Topics.PAYMENT_EVENTS, EventEnvelope.of(EventTypes.PAYMENT_SUCCEEDED, event.orderId(),
                    event.correlationId(), new PaymentSucceeded(payment.getPaymentId(), amount)));
            log.info("Charged {} {} to {} for order {}", amount, reserved.currency(), reserved.customerId(), orderId);
            return PaymentStatus.CHARGED;
        }

        // 0 rows changed: either the customer has too little money, or there is no such customer.
        FailureReason reason = balances.existsById(reserved.customerId())
                ? FailureReason.INSUFFICIENT_FUNDS : FailureReason.UNKNOWN_CUSTOMER;
        payments.save(Payment.failed(orderId, reserved.customerId(), amount, reserved.currency(), reason));
        outbox.append(Topics.PAYMENT_EVENTS, EventEnvelope.of(EventTypes.PAYMENT_FAILED, event.orderId(),
                event.correlationId(), new PaymentFailed(reason)));
        log.info("Payment failed for order {}: {}", orderId, reason);
        return PaymentStatus.FAILED;
    }

    /**
     * Compensation (decision D6: {@code OrderCancelled} is the single trigger). Refund if charged; if Payment hasn't
     * seen the order yet, leave a marker so a later {@code StockReserved} is never charged. Returns the payment
     * status after this event, or null if it was a duplicate or there was nothing to do.
     */
    @Transactional
    public PaymentStatus handleOrderCancelled(EventEnvelope<OrderCancelled> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return null;
        }
        String orderId = event.orderId().toString();
        // Locking read: waits for a charge of this order that is committing right now, then sees its result.
        Optional<Payment> existing = payments.findForUpdate(orderId);
        if (existing.isEmpty()) {
            payments.save(Payment.cancelledBeforeCharge(orderId, event.payload().customerId()));
            log.info("Order {} cancelled before any charge; marker stored", orderId);
            return PaymentStatus.CANCELLED_BEFORE_CHARGE;
        }
        Payment payment = existing.get();
        if (payment.getStatus() != PaymentStatus.CHARGED) {
            // FAILED: nothing was taken. REFUNDED / marker: already handled.
            log.info("Order {} cancelled; payment is {}, nothing to refund", orderId, payment.getStatus());
            return null;
        }
        balances.refund(payment.getCustomerId(), payment.getAmount(), Instant.now());
        payment.markRefunded();
        outbox.append(Topics.PAYMENT_EVENTS, EventEnvelope.of(EventTypes.PAYMENT_REFUNDED, event.orderId(),
                event.correlationId(), new PaymentRefunded(payment.getPaymentId(), payment.getAmount())));
        log.info("Refunded {} to {} for cancelled order {}", payment.getAmount(), payment.getCustomerId(), orderId);
        return PaymentStatus.REFUNDED;
    }
}
