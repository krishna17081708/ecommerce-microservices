package dev.concord.inventory.reservation;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Inventory's record of one order. The primary key (order id) guarantees at most one reservation per order. */
@Entity
@Table(name = "reservations")
public class Reservation {

    @Id
    @Column(name = "order_id", columnDefinition = "char(36)")
    private String orderId;

    @Column(name = "customer_id", nullable = false, length = 64)
    private String customerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ReservationStatus status;

    /** NULL only for a cancellation marker. */
    @Column(name = "total_amount", precision = 12, scale = 2)
    private BigDecimal totalAmount;

    @Column(name = "currency", columnDefinition = "char(3)")
    private String currency;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "reservation_items", joinColumns = @JoinColumn(name = "order_id"))
    private List<ReservationItem> items = new ArrayList<>();

    protected Reservation() {
        // for JPA
    }

    public Reservation(String orderId, String customerId, ReservationStatus status, BigDecimal totalAmount,
                       String currency, List<ReservationItem> items) {
        this.orderId = orderId;
        this.customerId = customerId;
        this.status = status;
        this.totalAmount = totalAmount;
        this.currency = currency;
        this.items = new ArrayList<>(items);
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    /** OrderCancelled arrived before OrderCreated: remember it, so a later OrderCreated reserves nothing. */
    public static Reservation cancelledMarker(String orderId, String customerId) {
        return new Reservation(orderId, customerId, ReservationStatus.CANCELLED, null, null, List.of());
    }

    /** The order was confirmed: the units are sold for good. */
    public void commit() {
        moveFrom(ReservationStatus.RESERVED, ReservationStatus.COMMITTED);
    }

    /** The order was cancelled: the caller gives the units back to stock. */
    public void release() {
        moveFrom(ReservationStatus.RESERVED, ReservationStatus.RELEASED);
    }

    private void moveFrom(ReservationStatus expected, ReservationStatus next) {
        if (status != expected) {
            throw new IllegalStateException("Reservation " + orderId + " is " + status + ", not " + expected);
        }
        this.status = next;
        this.updatedAt = Instant.now();
    }

    public String getOrderId() {
        return orderId;
    }

    public String getCustomerId() {
        return customerId;
    }

    public ReservationStatus getStatus() {
        return status;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public String getCurrency() {
        return currency;
    }

    public List<ReservationItem> getItems() {
        return List.copyOf(items);
    }
}
