package dev.concord.messaging.kafka;

import dev.concord.events.EventTypes;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

import java.nio.charset.StandardCharsets;

/** Small helpers for reading Concord events from Kafka records. */
public final class EventRecords {

    private EventRecords() {
    }

    /**
     * The {@code eventType} header, or {@code null} if missing. Listeners check it before parsing: one topic carries
     * several event types (decision D5), and most of them are not for the listening service.
     */
    public static String eventType(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader(EventTypes.HEADER);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
