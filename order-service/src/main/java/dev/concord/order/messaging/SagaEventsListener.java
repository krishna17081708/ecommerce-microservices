package dev.concord.order.messaging;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import dev.concord.messaging.kafka.EventRecords;
import dev.concord.order.application.OrderSagaService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Order listens to {@code inventory.events} (for {@code StockRejected}) and {@code payment.events} (for
 * {@code PaymentSucceeded} / {@code PaymentFailed}). {@code StockReserved}, {@code StockReleased} and
 * {@code PaymentRefunded} are not Order's business and are skipped by header.
 *
 * <p>Order only needs the envelope (event id, type, order id, correlation id), not the payload fields, so the payload
 * is read as a generic JSON tree.
 */
@Component
public class SagaEventsListener {

    private static final Logger log = LoggerFactory.getLogger(SagaEventsListener.class);
    private static final TypeReference<EventEnvelope<JsonNode>> ENVELOPE = new TypeReference<>() {
    };

    private final OrderSagaService saga;
    private final ObjectMapper objectMapper;

    public SagaEventsListener(OrderSagaService saga, ObjectMapper objectMapper) {
        this.saga = saga;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = {Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS})
    public void onEvent(ConsumerRecord<String, String> record) {
        String eventType = EventRecords.eventType(record);
        switch (eventType) {
            case EventTypes.STOCK_REJECTED -> saga.onStockRejected(read(record));
            case EventTypes.PAYMENT_FAILED -> saga.onPaymentFailed(read(record));
            case EventTypes.PAYMENT_SUCCEEDED -> saga.onPaymentSucceeded(read(record));
            case null, default -> log.debug("Skipping {} from {} for order {}", eventType, record.topic(), record.key());
        }
    }

    private EventEnvelope<JsonNode> read(ConsumerRecord<String, String> record) {
        return objectMapper.readValue(record.value(), ENVELOPE);
    }
}
