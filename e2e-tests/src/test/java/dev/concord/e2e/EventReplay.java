package dev.concord.e2e;

import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Tools for the M4 "replay every event twice" proof: copy topics, wait for consumers to catch up, snapshot the DBs. */
final class EventReplay {

    static final List<String> TOPICS = List.of(Topics.ORDER_EVENTS, Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS,
            Topics.AUTH_EVENTS);

    /** Which consumer group reads which topics, and which event types it actually handles (decision D5). */
    static final Map<String, List<String>> GROUP_TOPICS = Map.of(
            "order-service", List.of(Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS),
            "inventory-service", List.of(Topics.ORDER_EVENTS),
            "payment-service", List.of(Topics.INVENTORY_EVENTS, Topics.ORDER_EVENTS, Topics.AUTH_EVENTS),
            "notification-service", List.of(Topics.ORDER_EVENTS));
    static final Map<String, Set<String>> HANDLED = Map.of(
            "order_db", Set.of(EventTypes.STOCK_REJECTED, EventTypes.PAYMENT_FAILED, EventTypes.PAYMENT_SUCCEEDED),
            "inventory_db", Set.of(EventTypes.ORDER_CREATED, EventTypes.ORDER_CONFIRMED, EventTypes.ORDER_CANCELLED),
            "payment_db", Set.of(EventTypes.STOCK_RESERVED, EventTypes.ORDER_CANCELLED, EventTypes.USER_REGISTERED),
            "notification_db", Set.of(EventTypes.ORDER_CONFIRMED, EventTypes.ORDER_CANCELLED));

    private final ConcordStack stack;

    EventReplay(ConcordStack stack) {
        this.stack = stack;
    }

    /** Every record currently in the event topics, with key, value and headers. */
    List<ConsumerRecord<String, String>> readEverything() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, stack.kafka.getBootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> all = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = TOPICS.stream().flatMap(t -> consumer.partitionsFor(t).stream())
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            long deadline = System.currentTimeMillis() + 30_000;
            while (partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("could not read the topics to the end");
                }
                consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                    if (r.offset() < end.get(new TopicPartition(r.topic(), r.partition()))) {
                        all.add(r);
                    }
                });
            }
        }
        return all;
    }

    /** Sends each record again, unchanged (same key, value and headers): exactly what a redelivery looks like. */
    void resend(List<ConsumerRecord<String, String>> records) throws Exception {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, stack.kafka.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (ConsumerRecord<String, String> r : records) {
                ProducerRecord<String, String> copy = new ProducerRecord<>(r.topic(), r.key(), r.value());
                for (Header h : r.headers()) {
                    copy.headers().add(h.key(), h.value());
                }
                producer.send(copy).get();
            }
        }
    }

    static String eventType(ConsumerRecord<String, String> r) {
        Header h = r.headers().lastHeader(EventTypes.HEADER);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    /**
     * Waits until the system is quiet: every consumer group has committed up to the end of its topics and every
     * outbox is drained, twice in a row (an outbox publish adds records, which consumers must then read).
     */
    void awaitQuiet() throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        int quietChecks = 0;
        while (quietChecks < 2) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("System did not become quiet in 2 minutes");
            }
            quietChecks = (allGroupsCaughtUp() && unpublishedOutboxRows() == 0) ? quietChecks + 1 : 0;
            Thread.sleep(1_000);
        }
    }

    private boolean allGroupsCaughtUp() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,
                stack.kafka.getBootstrapServers()))) {
            Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, stack.kafka.getBootstrapServers());
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            try (KafkaConsumer<String, String> probe = new KafkaConsumer<>(props)) {
                for (var group : GROUP_TOPICS.entrySet()) {
                    Map<TopicPartition, OffsetAndMetadata> committed =
                            admin.listConsumerGroupOffsets(group.getKey()).partitionsToOffsetAndMetadata().get();
                    List<TopicPartition> partitions = group.getValue().stream()
                            .flatMap(t -> probe.partitionsFor(t).stream())
                            .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
                    for (var end : probe.endOffsets(partitions).entrySet()) {
                        OffsetAndMetadata c = committed.get(end.getKey());
                        long position = c == null ? 0 : c.offset();
                        if (position < end.getValue()) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private long unpublishedOutboxRows() throws Exception {
        long total = 0;
        for (String db : List.of("order_db", "inventory_db", "payment_db", "auth_db")) {
            total += singleLong("SELECT COUNT(*) FROM " + db + ".outbox WHERE published_at IS NULL");
        }
        return total;
    }

    long duplicateCount(String db) throws Exception {
        return singleLong("SELECT COALESCE(SUM(duplicate_count), 0) FROM " + db + ".processed_events");
    }

    long singleLong(String sql) throws Exception {
        try (Connection c = stack.rootConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * The business state of the whole system, as text: every order, product, reservation, balance, payment and
     * notification, and
     * how many events each service has written to its outbox. If a replay changed anything, this changes.
     */
    Map<String, List<String>> snapshot() throws Exception {
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("orders", "SELECT id, status, COALESCE(cancel_reason,''), version FROM order_db.orders ORDER BY id");
        queries.put("products", "SELECT id, available FROM inventory_db.products ORDER BY id");
        queries.put("reservations", "SELECT order_id, status FROM inventory_db.reservations ORDER BY order_id");
        queries.put("balances", "SELECT customer_id, balance FROM payment_db.customer_balances ORDER BY customer_id");
        queries.put("payments", "SELECT order_id, status FROM payment_db.payments ORDER BY order_id");
        queries.put("notifications", "SELECT order_id, type, customer_id, event_id FROM notification_db.notifications "
                + "ORDER BY order_id, type");
        queries.put("outbox", "SELECT 'order', COUNT(*) FROM order_db.outbox UNION ALL "
                + "SELECT 'inventory', COUNT(*) FROM inventory_db.outbox UNION ALL "
                + "SELECT 'payment', COUNT(*) FROM payment_db.outbox");
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        try (Connection c = stack.rootConnection(); Statement st = c.createStatement()) {
            for (var q : queries.entrySet()) {
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = st.executeQuery(q.getValue())) {
                    int columns = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int i = 1; i <= columns; i++) {
                            row.append(i > 1 ? "|" : "").append(rs.getString(i));
                        }
                        rows.add(row.toString());
                    }
                }
                snapshot.put(q.getKey(), rows);
            }
        }
        return snapshot;
    }
}
