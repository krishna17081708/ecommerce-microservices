package dev.concord.admin.consistency;

import dev.concord.admin.AdminProperties;
import dev.concord.admin.client.ServiceClient;
import dev.concord.admin.client.Views.AdminOrder;
import dev.concord.admin.client.Views.Notifications;
import dev.concord.admin.client.Views.OrderList;
import dev.concord.admin.client.Views.OutboxRow;
import dev.concord.admin.client.Views.OutboxView;
import dev.concord.admin.client.Views.PaymentRow;
import dev.concord.admin.client.Views.Payments;
import dev.concord.admin.client.Views.ProcessedView;
import dev.concord.admin.client.Views.ReservationRow;
import dev.concord.admin.client.Views.Reservations;
import dev.concord.admin.client.Views.StockRow;
import dev.concord.admin.client.Views.UserRow;
import dev.concord.admin.client.Views.WalletRow;
import dev.concord.admin.overview.EventLogQueries;
import dev.concord.admin.overview.EventLogQueries.LoggedEvent;
import dev.concord.admin.overview.Section;
import dev.concord.admin.trace.Topology;
import dev.concord.events.EventTypes;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

/**
 * The consistency rules of design §7, checked on the running system, from each service's own admin view: the same
 * rules as the M5 e2e checker, without reading anyone's database (the checker may, because it is a test).
 *
 * <p>The system never stands still while the report runs, so anything that changed less than {@code settle-grace} ago
 * is counted as "in flight" and not judged: an order that settled 2 s ago may not have its notification yet, and an
 * event published 1 s ago may not be in the event log yet. The exact equalities are checked on everything older.
 * Cost: a real problem appears on the report up to {@code settle-grace} late.
 *
 * <p>Each service's answer is a separate snapshot taken at a slightly different moment (there is no global
 * transaction across services). The grace window is what makes that safe for settled data.
 */
@Service
public class ConsistencyService {

    static final int MAX_LISTED = 25;
    static final int EXPORT_LIMIT = 20_000;

    public enum Status { OK, VIOLATED, UNKNOWN }

    public record Rule(int id, String title, Status status, long checked, long violationCount,
                       List<String> violations, String note) {
    }

    public record Report(Instant checkedAt, boolean consistent, long settledOrders, long inFlightOrders,
                         long kafkaRecords, long distinctEvents, long duplicatesSkipped, long settleGraceSeconds,
                         List<Rule> rules, List<String> warnings) {
    }

    private final ServiceClient services;
    private final EventLogQueries log;
    private final AdminProperties properties;

    public ConsistencyService(ServiceClient services, EventLogQueries log, AdminProperties properties) {
        this.services = services;
        this.log = log;
        this.properties = properties;
    }

    public Report check() {
        Instant now = Instant.now();
        Instant settledBefore = now.minus(properties.settleGrace());
        Snapshot s = load();
        List<String> warnings = new ArrayList<>(s.errors);
        s.truncated.forEach(t -> warnings.add(t + " was cut at " + EXPORT_LIMIT + " rows: checks that need all of it "
                + "are skipped"));

        Map<String, AdminOrder> orders = s.orders == null ? Map.of() : s.orders.rows().stream()
                .collect(Collectors.toMap(AdminOrder::orderId, o -> o));
        Map<String, AdminOrder> settled = orders.values().stream()
                .filter(o -> !o.status().equals("PENDING") && o.updatedAt().isBefore(settledBefore))
                .collect(Collectors.toMap(AdminOrder::orderId, o -> o));

        List<Rule> rules = List.of(
                ordersAreFinal(s, now),
                stockReconciles(s, orders, settled),
                moneyReconciles(s, orders, settled),
                eventsOnceEach(s, settled, settledBefore),
                oneNotificationPerFinalOrder(s, orders, settled),
                oneWalletPerCustomer(s, settledBefore));
        long processedDuplicates = s.processed.values().stream().filter(v -> v != null)
                .flatMap(v -> v.rows().stream()).mapToLong(r -> r.duplicateCount()).sum();
        Set<String> distinct = s.log.stream().map(LoggedEvent::eventId).filter(id -> id != null)
                .collect(Collectors.toSet());
        boolean consistent = rules.stream().allMatch(r -> r.status() == Status.OK);
        return new Report(now, consistent, settled.size(), orders.size() - settled.size(), s.log.size(),
                distinct.size(), processedDuplicates, properties.settleGrace().toSeconds(), rules, warnings);
    }

    // ------------------------------------------------------------------ rule 1

    private Rule ordersAreFinal(Snapshot s, Instant now) {
        if (s.orders == null) {
            return unknown(1, "Every order ends CONFIRMED or CANCELLED", "order");
        }
        long limit = properties.orderTimeout().plus(properties.settleGrace()).toSeconds();
        List<String> v = new ArrayList<>();
        s.orders.rows().stream().filter(o -> o.status().equals("PENDING")).forEach(o -> {
            long age = java.time.Duration.between(o.createdAt(), now).toSeconds();
            if (age > limit) {
                v.add("order " + o.orderId() + " is still PENDING after " + age + " s (timeout "
                        + properties.orderTimeout().toSeconds() + " s)");
            }
        });
        return rule(1, "Every order ends CONFIRMED or CANCELLED", s.orders.rows().size(), v,
                "PENDING is allowed for up to the order timeout plus " + properties.settleGrace().toSeconds() + " s");
    }

    // ------------------------------------------------------------------ rule 2

    private Rule stockReconciles(Snapshot s, Map<String, AdminOrder> orders, Map<String, AdminOrder> settled) {
        String title = "Stock: what was taken is exactly what reservations hold";
        if (s.stock == null || s.reservations == null || s.orders == null) {
            return unknown(2, title, s.stock == null || s.reservations == null ? "inventory" : "order");
        }
        List<String> v = new ArrayList<>();
        for (StockRow p : s.stock) {
            if (!p.reconciles()) {
                v.add(p.productId() + ": received " + p.stockReceived() + " - available " + p.available() + " = "
                        + (p.stockReceived() - p.available()) + ", but reservations hold " + (p.reserved() + p.committed()));
            }
        }
        Map<String, ReservationRow> reservations = s.reservations.rows().stream()
                .collect(Collectors.toMap(ReservationRow::orderId, r -> r));
        settled.values().forEach(o -> {
            ReservationRow r = reservations.get(o.orderId());
            String rs = r == null ? null : r.status();
            boolean ok = o.status().equals("CONFIRMED") ? "COMMITTED".equals(rs)
                    : rs != null && Set.of("REJECTED", "RELEASED", "CANCELLED").contains(rs);
            if (!ok) {
                v.add("order " + o.orderId() + " is " + o.status() + " but its reservation is " + rs);
            }
            if (r != null && Set.of("COMMITTED", "RESERVED", "RELEASED").contains(rs)
                    && !items(r).equals(items(o))) {
                v.add("order " + o.orderId() + " ordered " + items(o) + " but reserved " + items(r));
            }
        });
        if (!s.orders.truncated() && !s.reservations.truncated()) {
            reservations.keySet().stream().filter(id -> !orders.containsKey(id))
                    .forEach(id -> v.add("reservation for unknown order " + id));
        }
        return rule(2, title, s.stock.size() + settled.size(), v,
                "per product: received - available = units in RESERVED + COMMITTED reservations (Inventory's own check)");
    }

    // ------------------------------------------------------------------ rule 3

    private Rule moneyReconciles(Snapshot s, Map<String, AdminOrder> orders, Map<String, AdminOrder> settled) {
        String title = "Money: charged = confirmed, cancelled orders never stay charged";
        if (s.payments == null || s.wallets == null || s.orders == null) {
            return unknown(3, title, s.orders == null ? "order" : "payment");
        }
        List<String> v = new ArrayList<>();
        Map<String, PaymentRow> payments = s.payments.rows().stream()
                .collect(Collectors.toMap(PaymentRow::orderId, p -> p));
        BigDecimal charged = BigDecimal.ZERO;
        BigDecimal confirmed = BigDecimal.ZERO;
        for (AdminOrder o : settled.values()) {
            PaymentRow p = payments.get(o.orderId());
            String ps = p == null ? null : p.status();
            if (o.status().equals("CONFIRMED")) {
                confirmed = confirmed.add(o.totalAmount());
                if (!"CHARGED".equals(ps)) {
                    v.add("order " + o.orderId() + " is CONFIRMED but its payment is " + ps);
                }
            } else if ("CHARGED".equals(ps)) {
                v.add("order " + o.orderId() + " was charged and then cancelled, but never REFUNDED");
            } else if (ps == null || !Set.of("REFUNDED", "FAILED", "CANCELLED_BEFORE_CHARGE").contains(ps)) {
                v.add("order " + o.orderId() + " is CANCELLED but its payment is " + ps);
            }
            if ("CHARGED".equals(ps)) {
                charged = charged.add(p.amount());
            }
            if (p != null && Set.of("CHARGED", "REFUNDED").contains(ps) && p.amount().compareTo(o.totalAmount()) != 0) {
                v.add("order " + o.orderId() + " totals " + o.totalAmount() + " but its payment is " + p.amount());
            }
        }
        if (charged.compareTo(confirmed) != 0) {
            v.add("settled orders: CHARGED payments sum to " + charged + " but CONFIRMED totals to " + confirmed);
        }
        for (WalletRow w : s.wallets) {
            if (!w.reconciles()) {
                v.add("wallet " + w.customerId() + ": opened with " + w.openingBalance() + ", holds " + w.balance()
                        + ", but its CHARGED payments sum to " + w.charged());
            }
        }
        if (!s.orders.truncated() && !s.payments.truncated()) {
            payments.keySet().stream().filter(id -> !orders.containsKey(id))
                    .forEach(id -> v.add("payment for unknown order " + id));
        }
        return rule(3, title, settled.size() + s.wallets.size(), v,
                "per wallet: opening balance - balance = its CHARGED payments (Payment's own check)");
    }

    // ------------------------------------------------------------------ rule 4

    private Rule eventsOnceEach(Snapshot s, Map<String, AdminOrder> settled, Instant settledBefore) {
        String title = "Events: every event published once, handled once, none dead-lettered";
        List<String> v = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Set<String> inKafka = s.log.stream().map(LoggedEvent::eventId).filter(id -> id != null)
                .collect(Collectors.toSet());
        Set<String> inOutboxes = new HashSet<>();
        boolean outboxesComplete = true;
        long checked = 0;
        for (String service : ServiceClient.PUBLISHERS) {
            OutboxView outbox = s.outboxes.get(service);
            if (outbox == null) {
                missing.add(service);
                outboxesComplete = false;
                continue;
            }
            outboxesComplete &= !outbox.truncated();
            for (OutboxRow row : outbox.rows()) {
                inOutboxes.add(row.eventId());
                checked++;
                if (row.publishedAt() == null) {
                    if (row.createdAt().isBefore(settledBefore)) {
                        v.add(service + ": " + row.eventType() + " " + row.eventId() + " was written but never published");
                    }
                } else if (row.publishedAt().isBefore(settledBefore) && !inKafka.contains(row.eventId())) {
                    v.add(service + ": " + row.eventType() + " " + row.eventId()
                            + " is marked published but is not in Kafka");
                }
            }
        }
        if (outboxesComplete) {
            s.log.stream().filter(e -> e.eventId() != null && !inOutboxes.contains(e.eventId()))
                    .map(e -> e.topic() + ": " + e.eventType() + " " + e.eventId() + " is in Kafka without an outbox row")
                    .distinct().forEach(v::add);
        }
        // every settled event was handled by each service that should handle it
        for (String service : ServiceClient.CONSUMERS) {
            ProcessedView processed = s.processed.get(service);
            if (processed == null) {
                missing.add(service);
                continue;
            }
            if (processed.truncated()) {
                continue;
            }
            Set<String> handled = processed.rows().stream().map(r -> r.eventId()).collect(Collectors.toSet());
            Set<String> types = Topology.HANDLED_BY.get(service);
            s.log.stream()
                    .filter(e -> e.eventId() != null && types.contains(e.eventType())
                            && e.receivedAt().isBefore(settledBefore) && !handled.contains(e.eventId()))
                    .map(e -> service + " never handled " + e.eventType() + " " + e.eventId() + " (key " + e.key() + ")")
                    .distinct().forEach(v::add);
        }
        // each saga step emitted exactly one event per settled order
        if (s.outboxes.get("order") != null && !s.outboxes.get("order").truncated()) {
            Map<String, Map<String, Integer>> counts = countByKey(s.outboxes.get("order").rows());
            settled.values().forEach(o -> {
                Map<String, Integer> c = counts.getOrDefault(o.orderId(), Map.of());
                expect(v, "order", o.orderId(), c, EventTypes.ORDER_CREATED, 1);
                expect(v, "order", o.orderId(), c, EventTypes.ORDER_CONFIRMED, o.status().equals("CONFIRMED") ? 1 : 0);
                expect(v, "order", o.orderId(), c, EventTypes.ORDER_CANCELLED, o.status().equals("CANCELLED") ? 1 : 0);
            });
        }
        if (s.deadLetters > 0) {
            v.add(s.deadLetters + " record(s) in the dead-letter topics (see Dead letters)");
        }
        if (!missing.isEmpty()) {
            return new Rule(4, title, Status.UNKNOWN, checked, v.size(), first(v),
                    "could not ask: " + String.join(", ", new java.util.TreeSet<>(missing)));
        }
        return rule(4, title, checked, v, "outbox rows vs the event log vs each service's inbox");
    }

    private static void expect(List<String> v, String service, String orderId, Map<String, Integer> counts,
                               String type, int expected) {
        int actual = counts.getOrDefault(type, 0);
        if (actual != expected) {
            v.add(service + " emitted " + actual + " x " + type + " for order " + orderId + ", expected " + expected);
        }
    }

    private static Map<String, Map<String, Integer>> countByKey(List<OutboxRow> rows) {
        Map<String, Map<String, Integer>> counts = new HashMap<>();
        rows.forEach(r -> counts.computeIfAbsent(r.messageKey(), k -> new HashMap<>()).merge(r.eventType(), 1, Integer::sum));
        return counts;
    }

    // ------------------------------------------------------------------ rule 5

    private Rule oneNotificationPerFinalOrder(Snapshot s, Map<String, AdminOrder> orders,
                                              Map<String, AdminOrder> settled) {
        String title = "One notification per final order, for its customer";
        if (s.notifications == null || s.orders == null) {
            return unknown(5, title, s.orders == null ? "order" : "notification");
        }
        Map<String, List<Views2>> byOrder = new HashMap<>();
        s.notifications.rows().forEach(n -> byOrder.computeIfAbsent(n.orderId(), k -> new ArrayList<>())
                .add(new Views2(n.type(), n.customerId())));
        List<String> v = new ArrayList<>();
        settled.values().forEach(o -> {
            String expected = o.status().equals("CONFIRMED") ? "ORDER_CONFIRMED" : "ORDER_CANCELLED";
            List<Views2> sent = byOrder.getOrDefault(o.orderId(), List.of());
            List<String> types = sent.stream().map(Views2::type).toList();
            if (!types.equals(List.of(expected))) {
                v.add("order " + o.orderId() + " is " + o.status() + " but has notifications " + types);
            }
            sent.stream().filter(n -> !n.customer().equals(o.customerId())).forEach(n -> v.add("order " + o.orderId()
                    + " belongs to " + o.customerId() + " but its notification went to " + n.customer()));
        });
        if (!s.orders.truncated() && !s.notifications.truncated()) {
            byOrder.keySet().stream().filter(id -> !orders.containsKey(id))
                    .forEach(id -> v.add("notification for unknown order " + id));
        }
        return rule(5, title, settled.size(), v, null);
    }

    private record Views2(String type, String customer) {
    }

    // ------------------------------------------------------------------ rule 6

    private Rule oneWalletPerCustomer(Snapshot s, Instant settledBefore) {
        String title = "Every customer account has a wallet";
        if (s.users == null || s.wallets == null) {
            return unknown(6, title, s.users == null ? "auth" : "payment");
        }
        Set<String> wallets = s.wallets.stream().map(WalletRow::customerId).collect(Collectors.toSet());
        List<String> v = new ArrayList<>();
        long checked = 0;
        for (UserRow u : s.users) {
            if (!u.role().equals("CUSTOMER") || !u.createdAt().isBefore(settledBefore)) {
                continue;
            }
            checked++;
            if (!wallets.contains(u.userId())) {
                v.add("customer " + u.userId() + " (signed up " + u.createdAt() + ") has no wallet");
            }
        }
        return rule(6, title, checked, v, "new accounts get theirs from UserRegistered (M8.5)");
    }

    // ------------------------------------------------------------------ loading

    private static final class Snapshot {
        OrderList orders;
        List<StockRow> stock;
        Reservations reservations;
        Payments payments;
        List<WalletRow> wallets;
        Notifications notifications;
        List<UserRow> users;
        final Map<String, OutboxView> outboxes = new HashMap<>();
        final Map<String, ProcessedView> processed = new HashMap<>();
        List<LoggedEvent> log = List.of();
        long deadLetters;
        final List<String> errors = new ArrayList<>();
        final List<String> truncated = new ArrayList<>();
    }

    private Snapshot load() {
        Snapshot s = new Snapshot();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Section<OrderList>> orders = Section.start(pool, () -> services.orders(null, EXPORT_LIMIT));
            Future<Section<List<StockRow>>> stock = Section.start(pool, services::stock);
            Future<Section<Reservations>> reservations = Section.start(pool, () -> services.reservations(EXPORT_LIMIT));
            Future<Section<Payments>> payments = Section.start(pool, () -> services.payments(EXPORT_LIMIT));
            Future<Section<List<WalletRow>>> wallets = Section.start(pool, services::wallets);
            Future<Section<Notifications>> notifications = Section.start(pool, () -> services.notifications(EXPORT_LIMIT));
            Future<Section<List<UserRow>>> users = Section.start(pool, services::users);
            Map<String, Future<Section<OutboxView>>> outboxes = new TreeMap<>();
            ServiceClient.PUBLISHERS.forEach(svc -> outboxes.put(svc, Section.start(pool, () -> services.outbox(svc))));
            Map<String, Future<Section<ProcessedView>>> processed = new TreeMap<>();
            ServiceClient.CONSUMERS.forEach(svc -> processed.put(svc, Section.start(pool, () -> services.processed(svc))));
            // the event log is read last, so it is at least as new as the outboxes: a row published before the
            // outbox snapshot is then either in the log already or still inside the grace window
            s.orders = take(s, "order: orders", Section.join(orders));
            s.stock = take(s, "inventory: stock", Section.join(stock));
            s.reservations = take(s, "inventory: reservations", Section.join(reservations));
            s.payments = take(s, "payment: payments", Section.join(payments));
            s.wallets = take(s, "payment: wallets", Section.join(wallets));
            s.notifications = take(s, "notification: notifications", Section.join(notifications));
            s.users = take(s, "auth: users", Section.join(users));
            outboxes.forEach((svc, f) -> {
                OutboxView view = take(s, svc + ": outbox", Section.join(f));
                if (view != null) {
                    s.outboxes.put(svc, view);
                }
            });
            processed.forEach((svc, f) -> {
                ProcessedView view = take(s, svc + ": inbox", Section.join(f));
                if (view != null) {
                    s.processed.put(svc, view);
                }
            });
        }
        s.log = log.allWithoutPayload();
        s.deadLetters = log.deadLetterCount();
        if (s.orders != null && s.orders.truncated()) s.truncated.add("order: orders");
        if (s.reservations != null && s.reservations.truncated()) s.truncated.add("inventory: reservations");
        if (s.payments != null && s.payments.truncated()) s.truncated.add("payment: payments");
        if (s.notifications != null && s.notifications.truncated()) s.truncated.add("notification: notifications");
        return s;
    }

    private static <T> T take(Snapshot s, String what, Section<T> section) {
        if (section.error() != null) {
            s.errors.add(what + " unavailable (" + section.error() + ")");
        }
        return section.data();
    }

    // ------------------------------------------------------------------ helpers

    private static Rule rule(int id, String title, long checked, List<String> violations, String note) {
        return new Rule(id, title, violations.isEmpty() ? Status.OK : Status.VIOLATED, checked, violations.size(),
                first(violations), note);
    }

    private static Rule unknown(int id, String title, String service) {
        return new Rule(id, title, Status.UNKNOWN, 0, 0, List.of(), "cannot check: " + service + " is unavailable");
    }

    private static List<String> first(List<String> violations) {
        return violations.size() <= MAX_LISTED ? violations : violations.subList(0, MAX_LISTED);
    }

    private static Map<String, Integer> items(AdminOrder o) {
        Map<String, Integer> m = new TreeMap<>();
        o.items().forEach(i -> m.merge(i.productId(), i.quantity(), Integer::sum));
        return m;
    }

    private static Map<String, Integer> items(ReservationRow r) {
        Map<String, Integer> m = new TreeMap<>();
        r.items().forEach(i -> m.merge(i.productId(), i.quantity(), Integer::sum));
        return m;
    }
}
