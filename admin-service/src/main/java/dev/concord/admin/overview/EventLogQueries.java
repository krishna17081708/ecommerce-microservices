package dev.concord.admin.overview;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Reads of the admin service's own tables (event_log, dead_letters). */
@Repository
public class EventLogQueries {

    public record LoggedEvent(String topic, int partition, long offset, String eventId, String key, String eventType,
                              String correlationId, Instant occurredAt, Instant receivedAt, String payload) {
    }

    public record DeadLetter(String topic, int partition, long offset, String originalTopic, String consumerGroup,
                             String key, String eventId, String eventType, String exceptionClass,
                             String exceptionMessage, Instant receivedAt, String payload) {
    }

    public record LogStats(long records, long distinctEvents, Instant lastReceivedAt) {
    }

    private final JdbcTemplate jdbc;

    public EventLogQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public LogStats stats() {
        return jdbc.queryForObject("SELECT COUNT(*), COUNT(DISTINCT event_id), MAX(received_at) FROM event_log",
                (rs, i) -> new LogStats(rs.getLong(1), rs.getLong(2), utc(rs.getObject(3, LocalDateTime.class))));
    }

    public List<LoggedEvent> forKey(String key) {
        return jdbc.query("SELECT topic, kafka_partition, kafka_offset, event_id, message_key, event_type, "
                + "correlation_id, occurred_at, received_at, payload FROM event_log WHERE message_key = ? "
                + "ORDER BY occurred_at, received_at", (rs, i) -> new LoggedEvent(rs.getString(1), rs.getInt(2),
                rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                utc(rs.getObject(8, LocalDateTime.class)), utc(rs.getObject(9, LocalDateTime.class)), rs.getString(10)),
                key);
    }

    /** Every record without payloads, for the consistency report (one row per Kafka record). */
    public List<LoggedEvent> allWithoutPayload() {
        return jdbc.query("SELECT topic, kafka_partition, kafka_offset, event_id, message_key, event_type, "
                + "correlation_id, occurred_at, received_at FROM event_log", (rs, i) -> new LoggedEvent(rs.getString(1),
                rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                utc(rs.getObject(8, LocalDateTime.class)), utc(rs.getObject(9, LocalDateTime.class)), null));
    }

    public long deadLetterCount() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM dead_letters", Long.class);
        return n == null ? 0 : n;
    }

    public List<DeadLetter> deadLetters(int limit) {
        return jdbc.query(DEAD_LETTER_SQL + " ORDER BY received_at DESC LIMIT ?", EventLogQueries::deadLetter, limit);
    }

    public List<DeadLetter> deadLettersForKey(String key) {
        return jdbc.query(DEAD_LETTER_SQL + " WHERE message_key = ? ORDER BY received_at", EventLogQueries::deadLetter,
                key);
    }

    private static final String DEAD_LETTER_SQL = "SELECT topic, kafka_partition, kafka_offset, original_topic, "
            + "consumer_group, message_key, event_id, event_type, exception_class, exception_message, received_at, "
            + "payload FROM dead_letters";

    private static DeadLetter deadLetter(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new DeadLetter(rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10),
                utc(rs.getObject(11, LocalDateTime.class)), rs.getString(12));
    }

    private static Instant utc(LocalDateTime t) {
        return t == null ? null : t.toInstant(ZoneOffset.UTC);
    }
}
