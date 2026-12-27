package dev.concord.admin.eventlog;

import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Copies every record of the event topics into {@code event_log}, and every dead letter into {@code dead_letters}.
 *
 * <p>The admin service has its own consumer group, so it receives every record without taking any away from the
 * services (each group gets its own copy of a topic). Each row's key is the record's position (topic, partition,
 * offset) and is written with {@code INSERT IGNORE}: if the admin service restarts before committing an offset and
 * reads a record again, nothing changes. That is the whole idempotency story here, because a read model is never
 * the source of truth.
 *
 * <p>A record that isn't a readable envelope is still stored (with NULL fields): the log must show what really is in
 * the topic, including garbage, which is exactly what a dead-letter investigation needs.
 */
@Component
public class EventLogListener {

    private static final Logger log = LoggerFactory.getLogger(EventLogListener.class);
    static final int MAX_EXCEPTION_MESSAGE = 1000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public EventLogListener(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @KafkaListener(id = "admin-event-log",
            topics = {Topics.ORDER_EVENTS, Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS, Topics.AUTH_EVENTS})
    public void onEvent(ConsumerRecord<String, String> record) {
        Envelope e = read(record);
        jdbc.update("""
                INSERT IGNORE INTO event_log (topic, kafka_partition, kafka_offset, event_id, message_key, event_type,
                                              correlation_id, occurred_at, received_at, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, record.topic(), record.partition(), record.offset(), e.eventId, truncate(record.key(), 64),
                e.eventType, truncate(e.correlationId, 64), utc(e.occurredAt), utc(Instant.now()), value(record));
    }

    @KafkaListener(id = "admin-dead-letters", topics = {Topics.ORDER_EVENTS + ".DLT", Topics.INVENTORY_EVENTS + ".DLT",
            Topics.PAYMENT_EVENTS + ".DLT", Topics.AUTH_EVENTS + ".DLT"})
    public void onDeadLetter(ConsumerRecord<String, String> record) {
        Envelope e = read(record);
        // headers written by Spring Kafka's DeadLetterPublishingRecoverer (messaging module, M4)
        jdbc.update("""
                INSERT IGNORE INTO dead_letters (topic, kafka_partition, kafka_offset, original_topic, consumer_group,
                                                 message_key, event_id, event_type, exception_class, exception_message,
                                                 received_at, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, record.topic(), record.partition(), record.offset(),
                truncate(header(record, "kafka_dlt-original-topic"), 100),
                truncate(header(record, "kafka_dlt-original-consumer-group"), 100),
                truncate(record.key(), 64), e.eventId, e.eventType,
                truncate(header(record, "kafka_dlt-exception-fqcn"), 300),
                truncate(header(record, "kafka_dlt-exception-message"), MAX_EXCEPTION_MESSAGE),
                utc(Instant.now()), value(record));
        log.warn("Dead letter on {}: {} {} for key {}", record.topic(), e.eventType, e.eventId, record.key());
    }

    private record Envelope(String eventId, String eventType, String correlationId, Instant occurredAt) {
    }

    private Envelope read(ConsumerRecord<String, String> record) {
        String typeHeader = header(record, EventTypes.HEADER);
        if (record.value() == null) {
            return new Envelope(null, typeHeader, null, null);
        }
        try {
            JsonNode node = json.readTree(record.value());
            String eventId = text(node, "eventId");
            if (eventId != null && eventId.length() != 36) {
                eventId = null; // not a UUID: don't let garbage into a CHAR(36) column
            }
            String type = typeHeader != null ? typeHeader : text(node, "eventType");
            String occurred = text(node, "occurredAt");
            Instant occurredAt = null;
            if (occurred != null) {
                try {
                    occurredAt = Instant.parse(occurred);
                } catch (RuntimeException notAnInstant) {
                    // keep NULL
                }
            }
            return new Envelope(eventId, truncate(type, 50), text(node, "correlationId"), occurredAt);
        } catch (JacksonException notJson) {
            return new Envelope(null, truncate(typeHeader, 50), null, null);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static String value(ConsumerRecord<String, String> record) {
        return record.value() == null ? "" : record.value();
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    static LocalDateTime utc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
