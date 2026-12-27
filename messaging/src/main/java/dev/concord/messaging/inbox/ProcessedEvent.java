package dev.concord.messaging.inbox;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** One row per event this service has already handled. Read-only view; rows are written by {@link ProcessedEvents}. */
@Entity
@Table(name = "processed_events")
public class ProcessedEvent {

    @Id
    @Column(name = "event_id", columnDefinition = "char(36)")
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 50)
    private String eventType;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    /** How many times the event arrived again after it was processed (redeliveries that were skipped). */
    @Column(name = "duplicate_count", nullable = false)
    private int duplicateCount;

    protected ProcessedEvent() {
        // for JPA
    }

    public String getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }

    public int getDuplicateCount() {
        return duplicateCount;
    }
}
