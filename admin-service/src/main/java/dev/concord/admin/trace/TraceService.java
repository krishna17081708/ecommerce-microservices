package dev.concord.admin.trace;

import dev.concord.admin.client.ServiceClient;
import dev.concord.admin.client.Views.AdminOrder;
import dev.concord.admin.client.Views.ProcessedRow;
import dev.concord.admin.overview.EventLogQueries;
import dev.concord.admin.overview.EventLogQueries.DeadLetter;
import dev.concord.admin.overview.EventLogQueries.LoggedEvent;
import dev.concord.admin.overview.Section;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * One order's story across the services (decision D1's promised "admin trace view"): every event with that order id
 * as its key, in the order the producers created them, and for each one which services handled it and when. This is
 * what choreography otherwise lacks: no single service knows the whole flow.
 */
@Service
public class TraceService {

    public enum Handling { HANDLED, NOT_YET, UNKNOWN }

    public record HandledBy(String service, Handling status, Instant processedAt, int duplicatesSkipped,
                            String error) {
    }

    public record TraceEvent(String eventId, String eventType, String topic, String producer, Instant occurredAt,
                             Instant receivedAt, String correlationId, int copiesInKafka, JsonNode payload,
                             List<HandledBy> handledBy) {
    }

    public record Trace(String orderId, Section<AdminOrder> order, List<TraceEvent> events,
                        List<DeadLetter> deadLetters, Instant generatedAt) {
    }

    private final ServiceClient services;
    private final EventLogQueries log;
    private final ObjectMapper json;

    public TraceService(ServiceClient services, EventLogQueries log, ObjectMapper json) {
        this.services = services;
        this.log = log;
        this.json = json;
    }

    /** Empty if neither the Order service nor the event log knows this id. */
    public java.util.Optional<Trace> trace(String orderId) {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Section<AdminOrder>> order = Section.start(pool, () -> services.order(orderId));
            List<LoggedEvent> records = log.forKey(orderId);

            // one entry per event id; a second Kafka record of the same event is a redelivery, counted as a copy
            Map<String, List<LoggedEvent>> byEvent = new LinkedHashMap<>();
            for (LoggedEvent r : records) {
                byEvent.computeIfAbsent(r.eventId() == null ? r.topic() + "@" + r.offset() : r.eventId(),
                        k -> new ArrayList<>()).add(r);
            }

            // ask each consumer, once, about all of this order's events it should have handled
            Map<String, List<String>> askFor = new HashMap<>();
            byEvent.values().forEach(copies -> {
                LoggedEvent first = copies.getFirst();
                if (first.eventId() != null && first.eventType() != null) {
                    Topology.handlersOf(first.eventType())
                            .forEach(s -> askFor.computeIfAbsent(s, k -> new ArrayList<>()).add(first.eventId()));
                }
            });
            Map<String, Future<Section<Map<String, ProcessedRow>>>> answers = new HashMap<>();
            askFor.forEach((service, ids) -> answers.put(service, Section.start(pool, () -> {
                Map<String, ProcessedRow> rows = new HashMap<>();
                services.processed(service, ids).rows().forEach(r -> rows.put(r.eventId(), r));
                return rows;
            })));
            Map<String, Section<Map<String, ProcessedRow>>> processed = new HashMap<>();
            answers.forEach((service, f) -> processed.put(service, Section.join(f)));

            List<TraceEvent> events = byEvent.values().stream().map(copies -> {
                LoggedEvent e = copies.getFirst();
                List<HandledBy> handled = e.eventType() == null ? List.of() : Topology.handlersOf(e.eventType())
                        .stream().map(service -> handledBy(service, e.eventId(), processed.get(service))).toList();
                return new TraceEvent(e.eventId(), e.eventType(), e.topic(), Topology.PRODUCER_OF_TOPIC.get(e.topic()),
                        e.occurredAt(), e.receivedAt(), e.correlationId(), copies.size(), parse(e.payload()), handled);
            }).toList();

            Section<AdminOrder> orderSection = Section.join(order);
            boolean unknown = orderSection.data() == null && events.isEmpty()
                    && orderSection.error() != null && orderSection.error().equals("HTTP 404");
            if (unknown) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new Trace(orderId, orderSection, events, log.deadLettersForKey(orderId),
                    Instant.now()));
        }
    }

    private static HandledBy handledBy(String service, String eventId, Section<Map<String, ProcessedRow>> answer) {
        if (answer == null || answer.data() == null) {
            return new HandledBy(service, Handling.UNKNOWN, null, 0, answer == null ? "not asked" : answer.error());
        }
        ProcessedRow row = answer.data().get(eventId);
        return row == null ? new HandledBy(service, Handling.NOT_YET, null, 0, null)
                : new HandledBy(service, Handling.HANDLED, row.processedAt(), row.duplicateCount(), null);
    }

    private JsonNode parse(String payload) {
        try {
            return payload == null || payload.isEmpty() ? null : json.readTree(payload);
        } catch (JacksonException notJson) {
            return json.getNodeFactory().textNode(payload);
        }
    }
}
