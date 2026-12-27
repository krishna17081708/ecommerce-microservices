package dev.concord.messaging.outbox;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Locks the oldest unpublished rows for this transaction.
     *
     * <p>{@code SKIP LOCKED} means: if another instance of this service already locked some rows, skip them instead
     * of waiting. So two publishers never send the same row at the same time, and neither blocks the other.
     */
    @Query(value = """
            SELECT * FROM outbox
            WHERE published_at IS NULL
            ORDER BY id
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockUnpublished(@Param("limit") int limit);

    long countByPublishedAtIsNull();

    List<OutboxEvent> findByMessageKey(String messageKey);

    /** M9 admin view: the newest rows first. */
    List<OutboxEvent> findAllByOrderByIdDesc(Limit limit);
}
