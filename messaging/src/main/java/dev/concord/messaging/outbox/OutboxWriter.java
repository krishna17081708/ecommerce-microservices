package dev.concord.messaging.outbox;

import dev.concord.events.EventEnvelope;
import dev.concord.events.UserEventEnvelope;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Saves an event into the outbox table.
 *
 * <p>{@code Propagation.MANDATORY}: this method refuses to run unless a transaction is already open. That is the
 * whole point of the outbox: the event must commit (or roll back) together with the business change that caused it.
 * Calling it outside a transaction is a bug, so it fails loudly instead of silently committing on its own.
 */
@Component
public class OutboxWriter {

    private final OutboxRepository repository;
    private final ObjectMapper objectMapper;

    public OutboxWriter(OutboxRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    /** An order (saga) event: the Kafka key is the order id. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String topic, EventEnvelope<?> envelope) {
        save(topic, envelope.eventId().toString(), envelope.orderId().toString(), envelope.eventType(), envelope);
    }

    /** An account event (M8.5): the Kafka key is the user id. Same table, same publisher, same guarantees. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String topic, UserEventEnvelope<?> envelope) {
        save(topic, envelope.eventId().toString(), envelope.userId(), envelope.eventType(), envelope);
    }

    private void save(String topic, String eventId, String messageKey, String eventType, Object envelope) {
        repository.save(new OutboxEvent(eventId, topic, messageKey, eventType, objectMapper.writeValueAsString(envelope)));
    }
}
