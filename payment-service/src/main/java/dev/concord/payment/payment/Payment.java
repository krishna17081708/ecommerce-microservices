package dev.concord.payment.payment;

import dev.concord.events.PaymentFailed.FailureReason;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Payment's record of one order. The primary key (order id) guarantees at most one charge per order. */
@Entity
@Table(name = "payments")
public class Payment {

    @Id
    @Column(name = "order_id", columnDefinition = "char(36)")
    private String orderId;

    @Column(name = "payment_id", nullable = false, columnDefinition = "char(36)")
    private String paymentId;

    @Column(name = "customer_id", nullable = false, length = 64)
    private String customerId;

    /** NULL only for a cancellation marker. */
    @Column(name = "amount", precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", columnDefinition = "char(3)")
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private PaymentStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_reason", length = 30)
    private FailureReason failureReason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {
        // for JPA
    }

    private Payment(String orderId, String customerId, BigDecimal amount, String currency, PaymentStatus status,
                    FailureReason failureReason) {
        this.orderId = orderId;
        this.paymentId = UUID.randomUUID().toString();
        this.customerId = customerId;
        this.amount = amount;
        this.currency = currency;
        this.status = status;
        this.failureReason = failureReason;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public static Payment charged(String orderId, String customerId, BigDecimal amount, String currency) {
        return new Payment(orderId, customerId, amount, currency, PaymentStatus.CHARGED, null);
    }

    public static Payment failed(String orderId, String customerId, BigDecimal amount, String currency,
                                 FailureReason reason) {
        return new Payment(orderId, customerId, amount, currency, PaymentStatus.FAILED, reason);
    }

    /** The order was cancelled before Payment heard about it: remember that, so it is never charged later. */
    public static Payment cancelledBeforeCharge(String orderId, String customerId) {
        return new Payment(orderId, customerId, null, null, PaymentStatus.CANCELLED_BEFORE_CHARGE, null);
    }

    public void markRefunded() {
        if (status != PaymentStatus.CHARGED) {
            throw new IllegalStateException("Only a CHARGED payment can be refunded; order " + orderId + " is " + status);
        }
        this.status = PaymentStatus.REFUNDED;
        this.updatedAt = Instant.now();
    }

    public String getOrderId() {
        return orderId;
    }

    public UUID getPaymentId() {
        return UUID.fromString(paymentId);
    }

    public String getCustomerId() {
        return customerId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public FailureReason getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
