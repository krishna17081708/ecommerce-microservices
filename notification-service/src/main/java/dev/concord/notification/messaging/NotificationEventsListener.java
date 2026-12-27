package dev.concord.notification.messaging;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderConfirmed;
import dev.concord.events.Topics;
import dev.concord.messaging.kafka.EventRecords;
import dev.concord.notification.notification.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Notification reads {@code order.events} in its own consumer group and acts only on the two final events;
 * {@code OrderCreated} is skipped by header (decision D5's cost). Offsets are committed after the handler's
 * transaction (ack mode RECORD); failures go through the shared retry + dead-letter handling.
 */
@Component
public class NotificationEventsListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventsListener.class);
    private static final TypeReference<EventEnvelope<OrderConfirmed>> ORDER_CONFIRMED = new TypeReference<>() {
    };
    private static final TypeReference<EventEnvelope<OrderCancelled>> ORDER_CANCELLED = new TypeReference<>() {
    };

    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;

    public NotificationEventsListener(NotificationService notificationService, ObjectMapper objectMapper) {
        this.notificationService = notificationService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = Topics.ORDER_EVENTS)
    public void onEvent(ConsumerRecord<String, String> record) {
        String eventType = EventRecords.eventType(record);
        switch (eventType) {
            case EventTypes.ORDER_CONFIRMED ->
                    notificationService.handleOrderConfirmed(objectMapper.readValue(record.value(), ORDER_CONFIRMED));
            case EventTypes.ORDER_CANCELLED ->
                    notificationService.handleOrderCancelled(objectMapper.readValue(record.value(), ORDER_CANCELLED));
            case null, default -> log.debug("Skipping {} for order {}", eventType, record.key());
        }
    }
}
