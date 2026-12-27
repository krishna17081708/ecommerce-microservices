package dev.concord.messaging.inbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, String> {

    /**
     * Inserts the event id, or does nothing if it is already there. Returns 1 for a new id, 0 for a duplicate.
     *
     * <p>{@code ON DUPLICATE KEY UPDATE event_id = event_id} is a no-op update, so MySQL reports 0 affected rows for a
     * duplicate. Chosen over {@code INSERT IGNORE}, which would also silently ignore other errors.
     */
    @Modifying
    @Query(value = """
            INSERT INTO processed_events (event_id, event_type, processed_at)
            VALUES (:eventId, :eventType, :processedAt)
            ON DUPLICATE KEY UPDATE event_id = event_id
            """, nativeQuery = true)
    int insertIfAbsent(@Param("eventId") String eventId, @Param("eventType") String eventType,
                       @Param("processedAt") Instant processedAt);
}
