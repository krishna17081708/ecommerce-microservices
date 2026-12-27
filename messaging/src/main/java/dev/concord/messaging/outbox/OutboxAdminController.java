package dev.concord.messaging.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.Limit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * M9: a read-only view of this service's outbox, for the admin service's consistency report ("every event written
 * was published, and reached Kafka"). Internal: the gateway routes no path to it (design D14), only the admin service
 * calls it, inside the network. Payloads are left out: the admin service reads them from Kafka itself.
 */
@RestController
@ConditionalOnWebApplication
public class OutboxAdminController {

    static final int MAX_ROWS = 20_000;

    private final OutboxRepository outbox;

    public OutboxAdminController(OutboxRepository outbox) {
        this.outbox = outbox;
    }

    public record OutboxRow(String eventId, String topic, String messageKey, String eventType, Instant createdAt,
                            Instant publishedAt) {
    }

    public record OutboxView(long unpublished, boolean truncated, List<OutboxRow> rows) {
    }

    @GetMapping("/admin/outbox")
    public OutboxView outbox(@RequestParam(defaultValue = "20000") int limit) {
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        List<OutboxRow> rows = outbox.findAllByOrderByIdDesc(Limit.of(capped + 1)).stream()
                .map(e -> new OutboxRow(e.getEventId(), e.getTopic(), e.getMessageKey(), e.getEventType(),
                        e.getCreatedAt(), e.getPublishedAt()))
                .toList();
        boolean truncated = rows.size() > capped;
        return new OutboxView(outbox.countByPublishedAtIsNull(), truncated, truncated ? rows.subList(0, capped) : rows);
    }
}
