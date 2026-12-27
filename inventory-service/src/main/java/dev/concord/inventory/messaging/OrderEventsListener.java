package dev.concord.inventory.messaging;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.OrderConfirmed;
import dev.concord.events.OrderCreated;
import dev.concord.events.Topics;
import dev.concord.inventory.reservation.ReservationService;
import dev.concord.messaging.kafka.EventRecords;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads {@code order.events}. One topic carries every Order event (decision D5), so the {@code eventType} header is
 * checked first, so only the events this service handles are parsed.
 *
 * <p>The offset is committed only after this method returns (ack mode RECORD), i.e. after the reservation
 * transaction has committed. Crash before that → Kafka redelivers → {@code ProcessedEvents} spots the duplicate.
 */
@Component
public class OrderEventsListener {

    private static final Logger log = LoggerFactory.getLogger(OrderEventsListener.class);
    private static final TypeReference<EventEnvelope<OrderCreated>> ORDER_CREATED = new TypeReference<>() {
    };
    private static final TypeReference<EventEnvelope<OrderConfirmed>> ORDER_CONFIRMED = new TypeReference<>() {
    };
    private static final TypeReference<EventEnvelope<OrderCancelled>> ORDER_CANCELLED = new TypeReference<>() {
    };

    private final ReservationService reservationService;
    private final ObjectMapper objectMapper;

    public OrderEventsListener(ReservationService reservationService, ObjectMapper objectMapper) {
        this.reservationService = reservationService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = Topics.ORDER_EVENTS)
    public void onOrderEvent(ConsumerRecord<String, String> record) {
        String eventType = EventRecords.eventType(record);
        switch (eventType) {
            case EventTypes.ORDER_CREATED ->
                    reservationService.handleOrderCreated(objectMapper.readValue(record.value(), ORDER_CREATED));
            case EventTypes.ORDER_CONFIRMED ->
                    reservationService.handleOrderConfirmed(objectMapper.readValue(record.value(), ORDER_CONFIRMED));
            case EventTypes.ORDER_CANCELLED ->
                    reservationService.handleOrderCancelled(objectMapper.readValue(record.value(), ORDER_CANCELLED));
            case null, default -> log.debug("Skipping {} for order {}", eventType, record.key());
        }
    }
}
