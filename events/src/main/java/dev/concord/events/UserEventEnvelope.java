package dev.concord.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The wrapper for account events (M8.5). It mirrors {@link EventEnvelope} field by field, except that the key is the
 * user id instead of an order id: a sign-up belongs to no order, and putting a user id into {@code orderId} would make
 * every log line and consistency check that reads that field lie.
 *
 * <p>{@code userId} is also the Kafka message key, so all events of one account land in one partition, in order.
 */
public record UserEventEnvelope<P>(
        UUID eventId,
        String eventType,
        int eventVersion,
        String userId,
        String correlationId,
        Instant occurredAt,
        P payload) {

    public UserEventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(payload, "payload");
        if (eventVersion < 1) {
            throw new IllegalArgumentException("eventVersion must be >= 1");
        }
    }

    /** Creates a version-1 envelope with a fresh event id and the current time. */
    public static <P> UserEventEnvelope<P> of(String eventType, String userId, String correlationId, P payload) {
        return new UserEventEnvelope<>(UUID.randomUUID(), eventType, 1, userId, correlationId, Instant.now(), payload);
    }
}
