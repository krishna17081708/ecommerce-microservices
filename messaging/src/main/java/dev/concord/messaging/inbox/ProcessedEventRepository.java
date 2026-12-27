package dev.concord.messaging.inbox;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, String> {

    /**
     * Inserts the event id, or, if it is already there, counts one more delivery. Returns <b>1 for a new id</b> and
     * <b>2 for a duplicate</b>.
     *
     * <p>Why the counter, instead of the no-op {@code ON DUPLICATE KEY UPDATE event_id = event_id} used in M2: MySQL
     * reports a no-op update as 0 rows <i>only</i> without the {@code CLIENT_FOUND_ROWS} flag, and MySQL Connector/J
     * sets that flag by default ({@code useAffectedRows=false}), so a duplicate came back as 1, exactly like a new row
     * (found by M3's tests). A real change on the duplicate path is reported as 2 whatever the flag, and the counter
     * is useful on its own: it shows how often Kafka redelivers. Chosen over {@code INSERT IGNORE}, which would also
     * silently ignore other errors.
     */
    @Modifying
    @Query(value = """
            INSERT INTO processed_events (event_id, event_type, processed_at, duplicate_count)
            VALUES (:eventId, :eventType, :processedAt, 0)
            ON DUPLICATE KEY UPDATE duplicate_count = duplicate_count + 1
            """, nativeQuery = true)
    int insertOrCountDuplicate(@Param("eventId") String eventId, @Param("eventType") String eventType,
                               @Param("processedAt") Instant processedAt);

    /** M9 admin view: the newest first. */
    List<ProcessedEvent> findAllByOrderByProcessedAtDesc(Limit limit);
}
