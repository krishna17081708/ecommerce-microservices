package dev.concord.notification.notification;

import dev.concord.events.EventEnvelope;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderConfirmed;
import dev.concord.messaging.inbox.ProcessedEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Turns final order events into customer notifications. Sending is simulated: the "email" is stored (for the UI)
 * and written to the log. Storing and logging happen inside the same transaction as the inbox record, so a crash
 * either keeps all three or none.
 *
 * <p>Duplicates are stopped twice: by the inbox (same eventId delivered again) and by the business check "this order
 * already has a notification of this type" (a different event saying the same thing, which only a bug upstream
 * could produce). The unique key on (order_id, type) backs the second check up in the database.
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    public enum Outcome { SENT, DUPLICATE_EVENT, ALREADY_NOTIFIED }

    private final NotificationRepository notifications;
    private final ProcessedEvents processedEvents;

    public NotificationService(NotificationRepository notifications, ProcessedEvents processedEvents) {
        this.notifications = notifications;
        this.processedEvents = processedEvents;
    }

    @Transactional
    public Outcome handleOrderConfirmed(EventEnvelope<OrderConfirmed> event) {
        return notify(event, event.payload().customerId(), NotificationType.ORDER_CONFIRMED,
                "Your order " + shortId(event) + " is confirmed. Total paid: "
                        + event.payload().totalAmount().toPlainString() + ".");
    }

    @Transactional
    public Outcome handleOrderCancelled(EventEnvelope<OrderCancelled> event) {
        String why = switch (event.payload().reason()) {
            case OUT_OF_STOCK -> "an item is out of stock. Nothing was charged.";
            case PAYMENT_FAILED -> "the payment did not go through. Nothing was charged.";
            case TIMEOUT -> "it could not be completed in time. Any amount charged will be refunded.";
            // M8.5: the customer may cancel after Payment charged but before Order heard back, so no "nothing charged"
            case CANCELLED_BY_CUSTOMER -> "you cancelled it. Any amount charged will be refunded.";
        };
        return notify(event, event.payload().customerId(), NotificationType.ORDER_CANCELLED,
                "Your order " + shortId(event) + " was cancelled: " + why);
    }

    private Outcome notify(EventEnvelope<?> event, String customerId, NotificationType type, String message) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for order {} ignored", event.eventType(), event.eventId(), event.orderId());
            return Outcome.DUPLICATE_EVENT;
        }
        String orderId = event.orderId().toString();
        if (notifications.existsByOrderIdAndType(orderId, type)) {
            log.warn("Order {} already has a {} notification; {} {} not sent again",
                    orderId, type, event.eventType(), event.eventId());
            return Outcome.ALREADY_NOTIFIED;
        }
        notifications.save(new Notification(event.eventId().toString(), orderId, customerId, type, message,
                Instant.now()));
        log.info("EMAIL to customer {} [{}]: {}", customerId, type, message);
        return Outcome.SENT;
    }

    private static String shortId(EventEnvelope<?> event) {
        return event.orderId().toString().substring(0, 8);
    }
}
