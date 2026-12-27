package dev.concord.inventory.product;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * A product and its reservable stock. Stock is never changed through this entity: it is changed only by the atomic
 * UPDATE statements in {@link ProductRepository}, so there is no read-modify-write gap.
 */
@Entity
@Table(name = "products")
public class Product {

    @Id
    @Column(name = "id", length = 64)
    private String id;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "price", nullable = false, precision = 12, scale = 2)
    private BigDecimal price;

    @Column(name = "currency", nullable = false, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "available", nullable = false)
    private int available;

    /** M9: units ever received into stock; never changed by reservations (see V4__products_stock_received.sql). */
    @Column(name = "stock_received", nullable = false, updatable = false)
    private int stockReceived;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Product() {
        // for JPA
    }

    public Product(String id, String name, BigDecimal price, String currency, int available) {
        this.id = id;
        this.name = name;
        this.price = price;
        this.currency = currency;
        this.available = available;
        this.stockReceived = available; // a new product: everything it received is still available
        this.updatedAt = Instant.now();
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public String getCurrency() {
        return currency;
    }

    public int getAvailable() {
        return available;
    }

    public int getStockReceived() {
        return stockReceived;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
