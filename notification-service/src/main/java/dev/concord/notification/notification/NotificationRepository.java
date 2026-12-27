package dev.concord.notification.notification;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface NotificationRepository extends JpaRepository<Notification, Long> {

    boolean existsByOrderIdAndType(String orderId, NotificationType type);

    /** Newest first; served by the index (customer_id, created_at). */
    List<Notification> findByCustomerIdOrderByCreatedAtDescIdDesc(String customerId, Limit limit);

    List<Notification> findByOrderId(String orderId);
}
