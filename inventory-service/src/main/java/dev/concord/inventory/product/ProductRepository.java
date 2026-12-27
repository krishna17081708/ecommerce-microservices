package dev.concord.inventory.product;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

public interface ProductRepository extends JpaRepository<Product, String> {

    /**
     * Decision D2: take {@code quantity} units only if that many are available, in ONE statement.
     *
     * <p>InnoDB locks the product row for the statement, so the check ({@code available >= quantity}) and the change
     * happen together: two orders for the last unit cannot both succeed. Returns 1 if reserved, 0 if not enough
     * stock (or no such product).
     *
     * <p>Compare with "SELECT available, check in Java, then UPDATE": without a lock, two transactions can both read
     * 1 and both subtract (lost update → oversold).
     */
    @Modifying
    @Query("""
            UPDATE Product p SET p.available = p.available - :quantity, p.updatedAt = :now
            WHERE p.id = :productId AND p.available >= :quantity
            """)
    int tryTake(@Param("productId") String productId, @Param("quantity") int quantity, @Param("now") Instant now);

    /** Puts units back (used when a multi-item order is only partly available, and later for compensation). */
    @Modifying
    @Query("""
            UPDATE Product p SET p.available = p.available + :quantity, p.updatedAt = :now
            WHERE p.id = :productId
            """)
    int giveBack(@Param("productId") String productId, @Param("quantity") int quantity, @Param("now") Instant now);
}
