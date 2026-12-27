package dev.concord.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The wrapper every Kafka message uses (docs/design.md, section 5).
 *
 * <p>{@code eventId} is what consumers use to detect duplicates. {@code orderId} is both the saga id and the Kafka
 * message key, so every event of one order goes to the same partition and is read in order.
 *
 * @param <P> the event-specific payload, for example {@link OrderCreated}
 */
public record EventEnvelope<P>(
        UUID eventId,
        String eventType,
        int eventVersion,
        UUID orderId,
        String correlationId,
        Instant occurredAt,
        P payload) {

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(payload, "payload");
        if (eventVersion < 1) {
            throw new IllegalArgumentException("eventVersion must be >= 1");
        }
    }

    /** Creates a version-1 envelope with a fresh event id and the current time. */
    public static <P> EventEnvelope<P> of(String eventType, UUID orderId, String correlationId, P payload) {
        return new EventEnvelope<>(UUID.randomUUID(), eventType, 1, orderId, correlationId, Instant.now(), payload);
    }
}
