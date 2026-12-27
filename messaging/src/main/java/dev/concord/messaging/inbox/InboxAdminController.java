package dev.concord.messaging.inbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.domain.Limit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * M9: a read-only view of this service's inbox ({@code processed_events}): which events it has handled, when, and how
 * many redeliveries it skipped. The admin service uses it for the consistency report and for "handled by" in one
 * order's event trace. Internal only (not routed by the gateway).
 */
@RestController
@ConditionalOnWebApplication
public class InboxAdminController {

    static final int MAX_ROWS = 20_000;

    private final ProcessedEventRepository processed;

    public InboxAdminController(ProcessedEventRepository processed) {
        this.processed = processed;
    }

    public record ProcessedRow(String eventId, String eventType, Instant processedAt, int duplicateCount) {
    }

    public record ProcessedView(boolean truncated, List<ProcessedRow> rows) {
    }

    /** Everything (newest first), or only the given ids: {@code ?eventId=a&eventId=b} (for one order's trace). */
    @GetMapping("/admin/processed")
    public ProcessedView processed(@RequestParam(required = false) List<String> eventId,
                                   @RequestParam(defaultValue = "20000") int limit) {
        if (eventId != null && !eventId.isEmpty()) {
            if (eventId.size() > 200) {
                throw new IllegalArgumentException("at most 200 event ids per request");
            }
            return new ProcessedView(false, processed.findAllById(eventId).stream().map(InboxAdminController::row).toList());
        }
        int capped = Math.clamp(limit, 1, MAX_ROWS);
        List<ProcessedRow> rows = processed.findAllByOrderByProcessedAtDesc(Limit.of(capped + 1)).stream()
                .map(InboxAdminController::row).toList();
        boolean truncated = rows.size() > capped;
        return new ProcessedView(truncated, truncated ? rows.subList(0, capped) : rows);
    }

    private static ProcessedRow row(ProcessedEvent e) {
        return new ProcessedRow(e.getEventId(), e.getEventType(), e.getProcessedAt(), e.getDuplicateCount());
    }
}
