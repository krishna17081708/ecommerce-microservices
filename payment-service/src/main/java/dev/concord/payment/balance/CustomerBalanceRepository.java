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

    /** Gives money back (refund after the order was cancelled). */
    @Modifying
    @Query("""
            UPDATE CustomerBalance b SET b.balance = b.balance + :amount, b.updatedAt = :now
            WHERE b.customerId = :customerId
            """)
    int refund(@Param("customerId") String customerId, @Param("amount") BigDecimal amount, @Param("now") Instant now);
}
