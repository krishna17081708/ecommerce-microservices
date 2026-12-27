package dev.concord.payment.payment;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, String> {

    /**
     * {@code SELECT … FOR UPDATE}: reads the latest committed row and locks it (or, if there is no row yet, locks the
     * gap where it would go, so a concurrent charge for this order has to wait for us). Used by the cancel path, which
     * must not decide "nothing to refund" while a charge for the same order is committing.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.orderId = :orderId")
    Optional<Payment> findForUpdate(@Param("orderId") String orderId);

    long countByStatus(PaymentStatus status);
}
