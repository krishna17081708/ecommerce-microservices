package dev.concord.notification.api;

import dev.concord.notification.notification.Notification;
import dev.concord.notification.notification.NotificationRepository;
import org.springframework.data.domain.Limit;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;

/**
 * {@code GET /notifications}: the calling customer's notifications, newest first, for the UI's "my notifications".
 * The customer comes from {@code X-Customer-Id} (decision D9) until M7, when the gateway sets it from a verified token;
 * a customer can only ever list their own.
 */
@RestController
public class NotificationController {

    static final String CUSTOMER_HEADER = "X-Customer-Id";
    private static final int MAX_LIMIT = 100;

    private final NotificationRepository notifications;

    public NotificationController(NotificationRepository notifications) {
        this.notifications = notifications;
    }

    public record NotificationResponse(long id, String orderId, String type, String message, Instant createdAt) {

        static NotificationResponse from(Notification n) {
            return new NotificationResponse(n.getId(), n.getOrderId(), n.getType().name(), n.getMessage(),
                    n.getCreatedAt());
        }
    }

    @GetMapping("/notifications")
    public List<NotificationResponse> mine(@RequestHeader(CUSTOMER_HEADER) String customerId,
                                           @RequestParam(defaultValue = "50") int limit) {
        if (customerId.isBlank() || customerId.length() > 64) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, CUSTOMER_HEADER + " must be 1-64 characters");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be 1-" + MAX_LIMIT);
        }
        return notifications.findByCustomerIdOrderByCreatedAtDescIdDesc(customerId, Limit.of(limit)).stream()
                .map(NotificationResponse::from).toList();
    }
}
