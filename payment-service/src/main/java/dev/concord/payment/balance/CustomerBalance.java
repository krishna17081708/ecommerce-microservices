package dev.concord.payment.balance;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * A customer's simulated wallet. The balance is never changed through this entity: only by the atomic UPDATE
 * statements in {@link CustomerBalanceRepository}, so there is no read-modify-write gap.
 */
@Entity
@Table(name = "customer_balances")
public class CustomerBalance {

    @Id
    @Column(name = "customer_id", length = 64)
    private String customerId;

    @Column(name = "balance", nullable = false, precision = 12, scale = 2)
    private BigDecimal balance;

    @Column(name = "currency", nullable = false, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected CustomerBalance() {
        // for JPA
    }

    public CustomerBalance(String customerId, BigDecimal balance, String currency) {
        this.customerId = customerId;
        this.balance = balance;
        this.currency = currency;
        this.updatedAt = Instant.now();
    }

    public String getCustomerId() {
        return customerId;
    }

    public BigDecimal getBalance() {
        return balance;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
