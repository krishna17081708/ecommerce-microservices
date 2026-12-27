package dev.concord.messaging.logging;

import dev.concord.events.Topics;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs before every {@code @KafkaListener} call (Spring Boot plugs a {@link RecordInterceptor} bean into the listener
 * containers): copies the event's {@code correlationId} and the record key (the order id) into the logging context,
 * and removes them after the record is handled. So every log line written while handling an event, in any service,
 * carries the id of the request that started the saga.
 *
 * <p>Cost: the JSON is parsed once more just for this. The events are small; the alternative (a correlation-id Kafka
 * header) would need an extra outbox column in every service.
 */
@Component
public class CorrelationIdRecordInterceptor implements RecordInterceptor<Object, Object> {

    private final ObjectMapper objectMapper;

    public CorrelationIdRecordInterceptor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
                                                    Consumer<Object, Object> consumer) {
        // On auth.events the key is a user id, not an order id: don't log it as "order=".
        boolean orderKeyed = !Topics.AUTH_EVENTS.equals(record.topic());
        LogContext.set(correlationIdOf(record.value()),
                orderKeyed && record.key() != null ? record.key().toString() : null);
        return record;
    }

    @Override
    public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        LogContext.clear();
    }

    private String correlationIdOf(Object value) {
        if (!(value instanceof String json)) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json).get("correlationId");
            return node == null || node.isNull() ? null : node.asString();
        } catch (JacksonException unreadable) {
            return null; // the listener will fail on it and the record goes to the DLT; nothing to log here
        }
    }
}
