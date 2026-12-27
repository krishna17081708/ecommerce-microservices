package dev.concord.messaging.outbox;

import dev.concord.events.EventEnvelope;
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

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String topic, EventEnvelope<?> envelope) {
        String json = objectMapper.writeValueAsString(envelope);
        repository.save(new OutboxEvent(
                envelope.eventId().toString(),
                topic,
                envelope.orderId().toString(),
                envelope.eventType(),
                json));
    }
}
