package dev.concord.inventory.messaging;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCreated;
import dev.concord.events.Topics;
import dev.concord.inventory.reservation.ReservationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * Reads {@code order.events}. One topic carries every Order event (decision D5), so the {@code eventType} header is
 * checked first and events this service doesn't handle yet are skipped without parsing.
 *
 * <p>The offset is committed only after this method returns (ack mode RECORD), i.e. after the reservation
 * transaction has committed. Crash before that → Kafka redelivers → {@code ProcessedEvents} spots the duplicate.
 */
@Component
public class OrderEventsListener {

    private static final Logger log = LoggerFactory.getLogger(OrderEventsListener.class);
    private static final TypeReference<EventEnvelope<OrderCreated>> ORDER_CREATED = new TypeReference<>() {
    };

    private final ReservationService reservationService;
    private final ObjectMapper objectMapper;

    public OrderEventsListener(ReservationService reservationService, ObjectMapper objectMapper) {
        this.reservationService = reservationService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = Topics.ORDER_EVENTS)
    public void onOrderEvent(ConsumerRecord<String, String> record) {
        String eventType = eventType(record);
        if (EventTypes.ORDER_CREATED.equals(eventType)) {
            reservationService.handleOrderCreated(objectMapper.readValue(record.value(), ORDER_CREATED));
        } else {
            // OrderConfirmed / OrderCancelled are handled from M3 on.
            log.debug("Skipping {} for order {}", eventType, record.key());
        }
    }

    private static String eventType(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader(EventTypes.HEADER);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
