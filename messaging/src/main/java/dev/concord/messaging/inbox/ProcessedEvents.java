package dev.concord.messaging.inbox;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Duplicate detection for Kafka consumers ("check + apply + record" in one local transaction).
 *
 * <p>Call {@link #firstTime} at the start of the consumer's transaction. It records the event id and says whether this
 * is the first delivery. Because the record is part of the same transaction as the business change:
 * <ul>
 *   <li>if the change commits, the id is stored, and any redelivery returns {@code false};</li>
 *   <li>if the change rolls back, the id is not stored, so the redelivery is processed normally.</li>
 * </ul>
 * Two deliveries racing each other are serialized by the primary key: the second insert waits for the first
 * transaction, then sees the duplicate.
 */
@Component
public class ProcessedEvents {

    private final ProcessedEventRepository repository;

    public ProcessedEvents(ProcessedEventRepository repository) {
        this.repository = repository;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean firstTime(UUID eventId, String eventType) {
        return repository.insertOrCountDuplicate(eventId.toString(), eventType, Instant.now()) == 1;
    }
}
