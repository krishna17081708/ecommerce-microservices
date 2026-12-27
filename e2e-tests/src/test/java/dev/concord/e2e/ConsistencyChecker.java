package dev.concord.e2e;

import dev.concord.events.EventTypes;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * The consistency rules of design §7, checked against the whole system after a proof test:
 * <ol>
 *   <li>every order older than the timeout is CONFIRMED or CANCELLED;</li>
 *   <li>per product, initial stock − available = units held by COMMITTED (+ RESERVED) reservations, and every
 *       order's reservation matches its status (CONFIRMED ⇔ COMMITTED);</li>
 *   <li>sum of CHARGED payments = sum of CONFIRMED order totals; a cancelled order is never left CHARGED (a charge
 *       that was cancelled must be REFUNDED); per customer, money taken = their CHARGED payments;</li>
 *   <li>no event lost or applied twice: every outbox row reached Kafka, every event a service handles is in its
 *       {@code processed_events} (the primary key allows it only once), each saga step emitted exactly one event per
 *       order, and nothing was dead-lettered;</li>
 *   <li>(M6) every final order has exactly one notification, of the kind matching its status, for its customer; no
 *       notification for an order that isn't final.</li>
 *   <li>(M8.5) every account created by sign-up during the test has exactly one wallet, opened with the welcome
 *       balance; every new wallet belongs to such an account. (Rule 3 counts a new wallet's money from that balance.)</li>
 * </ol>
 *
 * <p>It reads every service's database through the test's root connection. That is only possible because all
 * databases live on one MySQL server (D8) and only in tests: the services themselves can't read each other's data.
 * The admin endpoint of M9 can offer the same checks through each service's own API.
 *
 * <p>It first waits until the system has <b>settled</b> (consumers caught up, outboxes drained, no PENDING order), so
 * the exact equalities don't fail just because an event is still on its way. All violations are collected, not only
 * the first one, so a failure says everything that is wrong.
 */
final class ConsistencyChecker {

    /** How much later than the timeout a PENDING order counts as stuck: one checker interval plus slack. */
    private static final long GRACE_SECONDS = 10;
    private static final Map<String, String> SERVICE_OF_DB = Map.of(
            "order_db", "order-service", "inventory_db", "inventory-service", "payment_db", "payment-service",
            "notification_db", "notification-service");
    /** Services that publish events (Notification only consumes, so it has no outbox). */
    private static final List<String> OUTBOX_DBS = List.of("order_db", "inventory_db", "payment_db", "auth_db");
    /** What Payment opens a signed-up user's wallet with (concord.payment.welcome-wallet.balance, M8.5). */
    static final BigDecimal WELCOME_BALANCE = new BigDecimal("5000.00");

    private final ConcordStack stack;
    private final EventReplay replay;
    private final ObjectMapper json = JsonMapper.builder().build();
    private final Map<String, Integer> initialStock;
    private final Map<String, BigDecimal> initialBalance;
    private final Set<String> initialUsers;
    private String lastSummary = "";

    /** Call right after the stack has started, before any order: the current stock and balances are the baseline. */
    ConsistencyChecker(ConcordStack stack) throws Exception {
        this.stack = stack;
        this.replay = new EventReplay(stack);
        Map<String, Integer> stock = new TreeMap<>();
        for (List<String> r : rows("SELECT id, available FROM inventory_db.products")) {
            stock.put(r.get(0), Integer.parseInt(r.get(1)));
        }
        Map<String, BigDecimal> balances = new TreeMap<>();
        for (List<String> r : rows("SELECT customer_id, balance FROM payment_db.customer_balances")) {
            balances.put(r.get(0), new BigDecimal(r.get(1)));
        }
        Set<String> users = new HashSet<>();
        rows("SELECT id FROM auth_db.users").forEach(r -> users.add(r.get(0)));
        this.initialStock = stock;
        this.initialBalance = balances;
        this.initialUsers = users;
    }

    /** Waits until settled, then fails with every violation found; returns a one-line summary when consistent. */
    String assertConsistent() throws Exception {
        List<String> violations = violations();
        if (!violations.isEmpty()) {
            throw new AssertionError(violations.size() + " consistency violation(s):\n  - "
                    + String.join("\n  - ", violations));
        }
        return lastSummary;
    }

    /** Waits until settled, then returns every violation of the rules (empty = consistent). */
    List<String> violations() throws Exception {
        settle();
        Snapshot s = load();
        List<String> v = new ArrayList<>();
        ordersAreFinal(v);
        stockReconciles(s, v);
        moneyReconciles(s, v);
        eventsOnceEach(s, v);
        oneNotificationPerFinalOrder(s, v);
        oneWalletPerNewAccount(s, v);
        lastSummary = summary(s);
        return v;
    }

    // ------------------------------------------------------------------ rule 1

    private void ordersAreFinal(List<String> v) throws Exception {
        for (List<String> r : rows("SELECT id, status, TIMESTAMPDIFF(SECOND, created_at, UTC_TIMESTAMP(6)) "
                + "FROM order_db.orders WHERE status NOT IN ('CONFIRMED', 'CANCELLED')")) {
            long ageSeconds = Long.parseLong(r.get(2));
            if (ageSeconds > ConcordStack.ORDER_TIMEOUT.toSeconds() + GRACE_SECONDS) {
                v.add("rule 1: order " + r.get(0) + " is " + r.get(1) + " after " + ageSeconds + " s");
            }
        }
    }

    // ------------------------------------------------------------------ rule 2

    private void stockReconciles(Snapshot s, List<String> v) {
        Map<String, Integer> held = new TreeMap<>();
        s.reservations.forEach((orderId, status) -> {
            if (status.equals("COMMITTED") || status.equals("RESERVED")) {
                s.reservationItems.getOrDefault(orderId, Map.of()).forEach((p, q) -> held.merge(p, q, Integer::sum));
            }
        });
        initialStock.forEach((product, initial) -> {
            int taken = initial - s.available.get(product);
            int inReservations = held.getOrDefault(product, 0);
            if (taken != inReservations) {
                v.add("rule 2: " + product + ": initial " + initial + " - available " + s.available.get(product)
                        + " = " + taken + " taken, but COMMITTED/RESERVED reservations hold " + inReservations);
            }
        });
        s.orders.forEach((orderId, o) -> {
            String r = s.reservations.get(orderId);
            boolean ok = switch (o.status) {
                case "CONFIRMED" -> "COMMITTED".equals(r);
                case "CANCELLED" -> r != null && Set.of("REJECTED", "RELEASED", "CANCELLED").contains(r);
                default -> true; // in flight; rule 1 judges it
            };
            if (!ok) {
                v.add("rule 2: order " + orderId + " is " + o.status + " but its reservation is " + r);
            }
            if (r != null && Set.of("COMMITTED", "RESERVED", "RELEASED").contains(r)
                    && !s.reservationItems.getOrDefault(orderId, Map.of()).equals(s.orderItems.get(orderId))) {
                v.add("rule 2: order " + orderId + " reserved " + s.reservationItems.get(orderId)
                        + " but ordered " + s.orderItems.get(orderId));
            }
        });
        s.reservations.keySet().stream().filter(id -> !s.orders.containsKey(id))
                .forEach(id -> v.add("rule 2: reservation for unknown order " + id));
    }

    // ------------------------------------------------------------------ rule 3

    private void moneyReconciles(Snapshot s, List<String> v) {
        BigDecimal charged = s.payments.values().stream().filter(p -> p.status.equals("CHARGED"))
                .map(p -> p.amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal confirmed = s.orders.values().stream().filter(o -> o.status.equals("CONFIRMED"))
                .map(o -> o.total).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (charged.compareTo(confirmed) != 0) {
            v.add("rule 3: CHARGED payments sum to " + charged + " but CONFIRMED orders to " + confirmed);
        }
        s.orders.forEach((orderId, o) -> {
            Payment p = s.payments.get(orderId);
            String ps = p == null ? null : p.status;
            if (o.status.equals("CONFIRMED") && !"CHARGED".equals(ps)) {
                v.add("rule 3: order " + orderId + " is CONFIRMED but its payment is " + ps);
            } else if (o.status.equals("CANCELLED") && "CHARGED".equals(ps)) {
                v.add("rule 3: order " + orderId + " was charged and then cancelled, but never REFUNDED");
            } else if (o.status.equals("CANCELLED")
                    && (ps == null || !Set.of("REFUNDED", "FAILED", "CANCELLED_BEFORE_CHARGE").contains(ps))) {
                v.add("rule 3: order " + orderId + " is CANCELLED but its payment is " + ps);
            }
            if (p != null && Set.of("CHARGED", "REFUNDED").contains(ps) && p.amount.compareTo(o.total) != 0) {
                v.add("rule 3: order " + orderId + " totals " + o.total + " but payment amount is " + p.amount);
            }
        });
        s.payments.keySet().stream().filter(id -> !s.orders.containsKey(id))
                .forEach(id -> v.add("rule 3: payment for unknown order " + id));
        s.balances.forEach((customer, now) -> {
            BigDecimal initial = initialBalance.getOrDefault(customer, WELCOME_BALANCE); // new wallet: welcome money
            BigDecimal taken = initial.subtract(now);
            BigDecimal chargedToCustomer = s.payments.values().stream()
                    .filter(p -> p.status.equals("CHARGED") && p.customer.equals(customer))
                    .map(p -> p.amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (taken.compareTo(chargedToCustomer) != 0) {
                v.add("rule 3: " + customer + " lost " + taken + " but has " + chargedToCustomer + " CHARGED");
            }
        });
    }

    // ------------------------------------------------------------------ rule 4

    private void eventsOnceEach(Snapshot s, List<String> v) {
        Set<String> outboxIds = new HashSet<>();
        s.outbox.forEach((db, rows) -> rows.forEach(e -> {
            outboxIds.add(e.eventId);
            if (!e.published) {
                v.add("rule 4: " + db + " outbox event " + e.eventId + " (" + e.type + ") never published");
            } else if (!s.kafka.containsKey(e.eventId)) {
                v.add("rule 4: " + db + " outbox event " + e.eventId + " (" + e.type + ") marked published, not in Kafka");
            }
        }));
        s.kafka.forEach((eventId, k) -> {
            if (!outboxIds.contains(eventId)) {
                v.add("rule 4: Kafka event " + eventId + " (" + k.type + ") has no outbox row");
            }
            for (var handled : EventReplay.HANDLED.entrySet()) {
                String db = handled.getKey();
                boolean readsTopic = EventReplay.GROUP_TOPICS.get(SERVICE_OF_DB.get(db)).contains(k.topic);
                if (readsTopic && handled.getValue().contains(k.type) && !s.processed.get(db).contains(eventId)) {
                    v.add("rule 4: " + db + " never processed " + k.type + " " + eventId + " (order " + k.orderId + ")");
                }
            }
        });

        // Each saga step emits exactly one event per order: two would mean the step was applied twice.
        Map<String, Map<String, Integer>> orderEvents = countByOrder(s.outbox.get("order_db"));
        Map<String, Map<String, Integer>> inventoryEvents = countByOrder(s.outbox.get("inventory_db"));
        Map<String, Map<String, Integer>> paymentEvents = countByOrder(s.outbox.get("payment_db"));
        s.orders.forEach((orderId, o) -> {
            Map<String, Integer> e = orderEvents.getOrDefault(orderId, Map.of());
            expect(v, "order_db", orderId, e, EventTypes.ORDER_CREATED, 1);
            expect(v, "order_db", orderId, e, EventTypes.ORDER_CONFIRMED, o.status.equals("CONFIRMED") ? 1 : 0);
            expect(v, "order_db", orderId, e, EventTypes.ORDER_CANCELLED, o.status.equals("CANCELLED") ? 1 : 0);
        });
        s.reservations.forEach((orderId, status) -> {
            Map<String, Integer> e = inventoryEvents.getOrDefault(orderId, Map.of());
            boolean reserved = Set.of("RESERVED", "COMMITTED", "RELEASED").contains(status);
            expect(v, "inventory_db", orderId, e, EventTypes.STOCK_RESERVED, reserved ? 1 : 0);
            expect(v, "inventory_db", orderId, e, EventTypes.STOCK_REJECTED, status.equals("REJECTED") ? 1 : 0);
            expect(v, "inventory_db", orderId, e, EventTypes.STOCK_RELEASED, status.equals("RELEASED") ? 1 : 0);
        });
        s.payments.forEach((orderId, p) -> {
            Map<String, Integer> e = paymentEvents.getOrDefault(orderId, Map.of());
            boolean charged = Set.of("CHARGED", "REFUNDED").contains(p.status);
            expect(v, "payment_db", orderId, e, EventTypes.PAYMENT_SUCCEEDED, charged ? 1 : 0);
            expect(v, "payment_db", orderId, e, EventTypes.PAYMENT_FAILED, p.status.equals("FAILED") ? 1 : 0);
            expect(v, "payment_db", orderId, e, EventTypes.PAYMENT_REFUNDED, p.status.equals("REFUNDED") ? 1 : 0);
        });

        if (s.deadLettered > 0) {
            v.add("rule 4: " + s.deadLettered + " record(s) in the dead-letter topics");
        }
    }

    private static void expect(List<String> v, String db, String orderId, Map<String, Integer> counts,
                               String type, int expected) {
        int actual = counts.getOrDefault(type, 0);
        if (actual != expected) {
            v.add("rule 4: " + db + " emitted " + actual + " x " + type + " for order " + orderId
                    + ", expected " + expected);
        }
    }

    private static Map<String, Map<String, Integer>> countByOrder(List<OutboxRow> rows) {
        Map<String, Map<String, Integer>> counts = new HashMap<>();
        rows.forEach(e -> counts.computeIfAbsent(e.orderId, k -> new HashMap<>()).merge(e.type, 1, Integer::sum));
        return counts;
    }

    // ------------------------------------------------------------------ rule 5 (M6)

    private void oneNotificationPerFinalOrder(Snapshot s, List<String> v) {
        s.orders.forEach((orderId, o) -> {
            List<String[]> sent = s.notifications.getOrDefault(orderId, List.of());
            String expected = switch (o.status) {
                case "CONFIRMED" -> "ORDER_CONFIRMED";
                case "CANCELLED" -> "ORDER_CANCELLED";
                default -> null; // in flight: nothing should have been sent yet
            };
            List<String> types = sent.stream().map(n -> n[0]).toList();
            if (expected == null ? !sent.isEmpty() : !types.equals(List.of(expected))) {
                v.add("rule 5: order " + orderId + " is " + o.status + " but has notifications " + types);
            }
            sent.stream().filter(n -> !n[1].equals(o.customer)).forEach(n -> v.add("rule 5: order " + orderId
                    + " belongs to " + o.customer + " but its notification went to " + n[1]));
        });
        s.notifications.keySet().stream().filter(id -> !s.orders.containsKey(id))
                .forEach(id -> v.add("rule 5: notification for unknown order " + id));
    }

    // ------------------------------------------------------------------ rule 6 (M8.5)

    private void oneWalletPerNewAccount(Snapshot s, List<String> v) {
        Set<String> newUsers = new HashSet<>(s.users);
        newUsers.removeAll(initialUsers);
        newUsers.stream().filter(u -> !s.balances.containsKey(u))
                .forEach(u -> v.add("rule 6: signed-up user " + u + " has no wallet"));
        s.balances.keySet().stream().filter(c -> !initialBalance.containsKey(c) && !newUsers.contains(c))
                .forEach(c -> v.add("rule 6: wallet " + c + " belongs to no account created by sign-up"));
        // the event itself: exactly one UserRegistered per new user (two would mean sign-up published twice)
        Map<String, Map<String, Integer>> authEvents = countByOrder(s.outbox.get("auth_db"));
        newUsers.forEach(u -> {
            int sent = authEvents.getOrDefault(u, Map.of()).getOrDefault(EventTypes.USER_REGISTERED, 0);
            int expected = 1;
            if (sent != expected) {
                v.add("rule 6: auth_db emitted " + sent + " x UserRegistered for user " + u + ", expected " + expected);
            }
        });
    }

    // ------------------------------------------------------------------ loading

    /** Consumers caught up, outboxes drained, and no order PENDING (or the timeout window plus grace has passed). */
    private void settle() throws Exception {
        long deadline = System.currentTimeMillis()
                + (ConcordStack.ORDER_TIMEOUT.toSeconds() + GRACE_SECONDS) * 1000 + 60_000;
        while (true) {
            replay.awaitQuiet();
            if (replay.singleLong("SELECT COUNT(*) FROM order_db.orders WHERE status = 'PENDING'") == 0
                    || System.currentTimeMillis() > deadline) {
                return;
            }
            Thread.sleep(1_000);
        }
    }

    private Snapshot load() throws Exception {
        Snapshot s = new Snapshot();
        for (List<String> r : rows("SELECT id, status, total_amount, COALESCE(cancel_reason, ''), customer_id "
                + "FROM order_db.orders")) {
            s.orders.put(r.get(0), new Order(r.get(1), new BigDecimal(r.get(2)), r.get(3), r.get(4)));
        }
        for (List<String> r : rows("SELECT order_id, type, customer_id FROM notification_db.notifications")) {
            s.notifications.computeIfAbsent(r.get(0), k -> new ArrayList<>()).add(new String[]{r.get(1), r.get(2)});
            s.notificationCount++;
        }
        s.orderItems = itemsByOrder("SELECT order_id, product_id, SUM(quantity) FROM order_db.order_items "
                + "GROUP BY order_id, product_id");
        for (List<String> r : rows("SELECT order_id, status FROM inventory_db.reservations")) {
            s.reservations.put(r.get(0), r.get(1));
        }
        s.reservationItems = itemsByOrder("SELECT order_id, product_id, SUM(quantity) "
                + "FROM inventory_db.reservation_items GROUP BY order_id, product_id");
        for (List<String> r : rows("SELECT id, available FROM inventory_db.products")) {
            s.available.put(r.get(0), Integer.parseInt(r.get(1)));
        }
        for (List<String> r : rows("SELECT order_id, status, customer_id, amount FROM payment_db.payments")) {
            s.payments.put(r.get(0), new Payment(r.get(1), r.get(2), r.get(3) == null ? null : new BigDecimal(r.get(3))));
        }
        for (List<String> r : rows("SELECT customer_id, balance FROM payment_db.customer_balances")) {
            s.balances.put(r.get(0), new BigDecimal(r.get(1)));
        }
        rows("SELECT id FROM auth_db.users").forEach(r -> s.users.add(r.get(0)));
        for (String db : OUTBOX_DBS) {
            List<OutboxRow> outbox = new ArrayList<>();
            for (List<String> r : rows("SELECT event_id, message_key, event_type, published_at IS NOT NULL FROM "
                    + db + ".outbox")) {
                outbox.add(new OutboxRow(r.get(0), r.get(1), r.get(2), r.get(3).equals("1")));
            }
            s.outbox.put(db, outbox);
        }
        for (String db : SERVICE_OF_DB.keySet()) {
            Set<String> processed = new HashSet<>();
            rows("SELECT event_id FROM " + db + ".processed_events").forEach(r -> processed.add(r.get(0)));
            s.processed.put(db, processed);
            s.duplicatesSkipped += replay.duplicateCount(db);
        }
        for (ConsumerRecord<String, String> r : replay.readEverything()) {
            String eventId = json.readTree(r.value()).get("eventId").asString();
            s.kafkaRecords++;
            s.kafka.putIfAbsent(eventId, new KafkaEvent(r.topic(), EventReplay.eventType(r), r.key()));
        }
        s.deadLettered = deadLetterCount();
        return s;
    }

    private Map<String, Map<String, Integer>> itemsByOrder(String sql) throws Exception {
        Map<String, Map<String, Integer>> items = new HashMap<>();
        for (List<String> r : rows(sql)) {
            items.computeIfAbsent(r.get(0), k -> new TreeMap<>()).put(r.get(1), Integer.parseInt(r.get(2)));
        }
        return items;
    }

    private long deadLetterCount() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, stack.kafka.getBootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = EventReplay.TOPICS.stream()
                    .flatMap(t -> consumer.partitionsFor(t + ".DLT").stream())
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            Map<TopicPartition, Long> begin = consumer.beginningOffsets(partitions);
            return consumer.endOffsets(partitions).entrySet().stream()
                    .mapToLong(e -> e.getValue() - begin.get(e.getKey())).sum();
        }
    }

    private String summary(Snapshot s) {
        Map<String, Long> byOutcome = new TreeMap<>();
        s.orders.values().forEach(o -> byOutcome.merge(
                o.status + (o.cancelReason.isEmpty() ? "" : "/" + o.cancelReason), 1L, Long::sum));
        return "orders=" + s.orders.size() + " " + byOutcome + ", notifications=" + s.notificationCount
                + ", Kafka records=" + s.kafkaRecords + " (distinct events=" + s.kafka.size()
                + "), duplicates skipped by inboxes=" + s.duplicatesSkipped;
    }

    private List<List<String>> rows(String sql) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        try (Connection c = stack.rootConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>(columns);
                for (int i = 1; i <= columns; i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private record Order(String status, BigDecimal total, String cancelReason, String customer) {
    }

    private record Payment(String status, String customer, BigDecimal amount) {
    }

    private record OutboxRow(String eventId, String orderId, String type, boolean published) {
    }

    private record KafkaEvent(String topic, String type, String orderId) {
    }

    private static final class Snapshot {
        final Map<String, Order> orders = new HashMap<>();
        Map<String, Map<String, Integer>> orderItems = Map.of();
        final Map<String, String> reservations = new HashMap<>();
        Map<String, Map<String, Integer>> reservationItems = Map.of();
        final Map<String, Integer> available = new HashMap<>();
        final Map<String, Payment> payments = new HashMap<>();
        final Map<String, BigDecimal> balances = new HashMap<>();
        final Set<String> users = new HashSet<>();
        final Map<String, List<OutboxRow>> outbox = new HashMap<>();
        final Map<String, Set<String>> processed = new HashMap<>();
        final Map<String, KafkaEvent> kafka = new HashMap<>();
        /** order id → [type, customer] of each notification sent for it */
        final Map<String, List<String[]>> notifications = new HashMap<>();
        long notificationCount;
        long kafkaRecords;
        long duplicatesSkipped;
        long deadLettered;
    }
}
