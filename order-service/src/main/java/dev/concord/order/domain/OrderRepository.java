package dev.concord.order.domain;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface OrderRepository extends JpaRepository<Order, String> {

    /** "My orders", newest first; served by the M1 index (customer_id, created_at). */
    List<Order> findByCustomerIdOrderByCreatedAtDesc(String customerId, Limit limit);

    /**
     * Ids of orders still PENDING that were created before {@code cutoff}, oldest first. Served by the
     * {@code (status, created_at)} index, so the checker doesn't scan the whole table.
     */
    @Query("SELECT o.id FROM Order o WHERE o.status = :status AND o.createdAt < :cutoff ORDER BY o.createdAt")
    List<String> findIdsByStatusCreatedBefore(@Param("status") OrderStatus status, @Param("cutoff") Instant cutoff,
                                              Limit limit);

    long countByStatus(OrderStatus status);
}
