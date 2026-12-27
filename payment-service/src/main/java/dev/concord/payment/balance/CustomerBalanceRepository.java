package dev.concord.payment.balance;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;

public interface CustomerBalanceRepository extends JpaRepository<CustomerBalance, String> {

    /**
     * Take {@code amount} from the balance only if it is enough, in ONE statement (the same pattern as stock, D2).
     *
     * <p>InnoDB locks the balance row for the statement, so two charges racing for the last money cannot both pass
     * the check. Returns 1 if charged, 0 if the balance is too low or the customer doesn't exist.
     */
    @Modifying
    @Query("""
            UPDATE CustomerBalance b SET b.balance = b.balance - :amount, b.updatedAt = :now
            WHERE b.customerId = :customerId AND b.balance >= :amount
            """)
    int tryCharge(@Param("customerId") String customerId, @Param("amount") BigDecimal amount,
                  @Param("now") Instant now);

    /**
     * Opens a wallet unless the customer already has one (M8.5). {@code INSERT IGNORE} turns a duplicate primary key
     * into "0 rows" instead of an error, in one statement, so two copies of the same sign-up event racing on two
     * threads can't both insert, and neither fails. Returns 1 if opened, 0 if a wallet existed.
     * (IGNORE would also skip a CHECK violation; the configured balance is validated to be >= 0 at startup.)
     */
    @Modifying
    @Query(value = """
            INSERT IGNORE INTO customer_balances (customer_id, balance, opening_balance, currency, updated_at)
            VALUES (:customerId, :balance, :balance, :currency, :now)
            """, nativeQuery = true)
    int openIfAbsent(@Param("customerId") String customerId, @Param("balance") BigDecimal balance,
                     @Param("currency") String currency, @Param("now") Instant now);

    /** Gives money back (refund after the order was cancelled). */
    @Modifying
    @Query("""
            UPDATE CustomerBalance b SET b.balance = b.balance + :amount, b.updatedAt = :now
            WHERE b.customerId = :customerId
            """)
    int refund(@Param("customerId") String customerId, @Param("amount") BigDecimal amount, @Param("now") Instant now);
}
