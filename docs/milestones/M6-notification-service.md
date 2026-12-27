# Concord — Milestone M6: Notification service

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M5 yet, paste
> those first.

---

You are my backend engineering tutor. Below is a description of milestone **M6** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Boot 4 / Spring Kafka 4 / Spring Data JPA / MySQL 8.4 specifics matter, tell me to check the official docs
rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory and Payment talk through Kafka in a
**choreography saga**; every order ends `CONFIRMED` or `CANCELLED`. Each service has a transactional **outbox** and an
idempotent **inbox** (`processed_events`). M5 added crash tests and a **consistency checker** that verifies stock,
money and events after every end-to-end test. What was missing: telling the **customer** how their order ended.

## What M6 delivered

1. **`notification-service`** (port 8084, its own database `notification_db` and MySQL user): listens to
   `order.events`, and for each `OrderConfirmed` / `OrderCancelled` stores one notification and logs one "email".
2. **`GET /notifications`**: the caller's notifications, newest first (for the UI's "my notifications" in M8).
3. **Three layers against duplicate emails**: inbox, business check, database unique keys (section 2).
4. **End-to-end**: the service runs in the e2e stack; the consistency checker has a **rule 5** (one notification per
   final order); the M4 replay snapshot includes notifications; a new crash test kills Notification during orders.

**"Done when"** (roadmap): duplicate events produce 0 duplicate notifications. ✅ (section 5: unit, Kafka and
end-to-end replay, from real runs). 73 tests pass on `./mvnw clean install`.

## 1. The flow

```
order.events (3 partitions, key = orderId)
   │   consumer group "notification-service": its own copy of every order event,
   │   independent of Inventory's and Payment's groups
   ▼
NotificationEventsListener: read the eventType header
   ├─ OrderCreated ............................. skip (D5: one topic per producer, so consumers skip types)
   ├─ OrderConfirmed ─┐
   └─ OrderCancelled ─┴─► NotificationService.notify(...)   ── ONE local transaction ──
                              1. inbox: processed_events INSERT … ON DUPLICATE KEY → seen? → DUPLICATE_EVENT
                              2. already a notification of this type for this order? → ALREADY_NOTIFIED (warn)
                              3. INSERT notifications row; log "EMAIL to customer … [TYPE]: message" → SENT
   offset committed after the transaction (ack mode RECORD); failures: retries → order.events.DLT (shared, M4)
```

Texts: confirmed → "Your order 1a2b3c4d is confirmed. Total paid: 998.00."; cancelled → the reason in plain words.
`OUT_OF_STOCK` and `PAYMENT_FAILED` say "Nothing was charged"; `TIMEOUT` says "Any amount charged will be refunded",
because a late payment may have been charged and then refunded (decision D3), so promising "nothing" would be wrong.

Notification is a **leaf**: nobody waits for it. If it's down, orders still complete; when it returns it continues
from its committed offsets and sends what it missed.

## 2. Three layers against duplicate emails

| Layer | Stops | Why it's needed |
|---|---|---|
| Inbox (`processed_events`, PK `event_id`) | the **same event** delivered again (Kafka redelivery after a crash, a replay) | the normal case of at-least-once delivery |
| Business check `existsByOrderIdAndType` | a **different event saying the same thing** (new eventId, e.g. a bug upstream emits a second `OrderConfirmed`) | the inbox can't see it: the id is new |
| Unique keys `uk_notifications_event_id`, `uk_notifications_order_type (order_id, type)` | anything the code misses (a future bug, a race) | the database is the last line of defence; a violation throws, so the record is retried and finally dead-lettered, never sent twice |

Why storing the email and the inbox record in **one transaction** matters: if the service crashes after the insert
but before committing, both disappear and the redelivery sends it (once). If it crashes after commit but before the
Kafka offset commit, the redelivery hits the inbox and is skipped. That second case **happened for real** in a crash
test (section 5).

The honest limit: this service only *simulates* sending. A real email provider is an external side effect outside our
transaction: you'd store the notification first, send afterwards, and pass an idempotency key (the notification id)
to the provider, accepting that a crash between "sent" and "marked sent" can still deliver twice (see section 6).

## 3. Consumer-only wiring

The shared `messaging` module (M2) contains the outbox, the inbox, Kafka error handling and correlation-id logging.
The other services scan all of `dev.concord`. Notification publishes nothing, so it scans only `messaging.inbox`,
`messaging.kafka` and `messaging.logging`. Scanning everything would start an outbox poller and require an `outbox`
table that stays empty forever. A Kafka flow test proves the parts it does need are wired: a poison record still
lands in `order.events.DLT` with `kafka_dlt-original-consumer-group: notification-service`, and log lines carry
`[corr=… order=…]`.

## 4. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `NotificationEventsListener` | header-based dispatch on `order.events` | one topic, several consumer groups (fan-out) |
| `NotificationService` | three-layer duplicate protection; store + log in one transaction | idempotent consumers; defence in depth |
| `Notification`, `NotificationType`, `V1__create_notification_tables.sql` | append-only table; `CHECK` on type; unique keys; index `(customer_id, created_at)` | constraints as the last guard; indexes for the read path |
| `NotificationController` | `GET /notifications`, header `X-Customer-Id` (D9), `limit` 1–100 | listing only your own data; bounded queries |
| `NotificationServiceApplication` | scans only the consumer parts of `messaging` | component scanning; not loading what you don't use |
| e2e: `ConsistencyChecker` rule 5, replay snapshot, `ProofIT` crash test | system-level proof | the same oracle grows with the system |

## 5. Tests (results from real runs)

Module tests (Testcontainers MySQL 8.4 + Kafka 4.4), **8 passing**:

| Test | Result |
|---|---|
| `OrderConfirmed` | one notification, exact text with the total, right customer and eventId |
| `OrderCancelled` × 3 reasons | text per reason (timeout promises a refund, not "nothing charged") |
| **Same event 3 times** ("done when") | `SENT, DUPLICATE_EVENT, DUPLICATE_EVENT`; 1 row; `duplicate_count = 2` |
| Different event, same order and type | `SENT, ALREADY_NOTIFIED`; 1 row |
| **Same event from 6 threads at once** | exactly 1 `SENT`, 5 `DUPLICATE_EVENT`, 1 row (the inbox's primary key serialises them) |
| Through Kafka: `OrderCreated` + `OrderConfirmed` twice | 1 notification; "Duplicate OrderConfirmed … ignored" logged; log line has `[corr=… order=…]` |
| `GET /notifications` | own notifications only, newest first; other customer → `[]`; missing header → 400; `limit=0` → 400 |
| Poison record | in `order.events.DLT` from group `notification-service`; the next event is still processed |

End-to-end (`./mvnw -pl e2e-tests verify`, **14 passing**; 7 in `ProofIT`, 7 in `SagaEndToEndIT`):

| Test | What happened in that run |
|---|---|
| **M4 replay, now including notifications** ("done when" at system level) | 62 records replayed twice; the snapshot (now with every notification's order, type, customer, event) was **identical: 16 orders, 16 notifications**. Inbox duplicates went from 134 (M5 run) to **166**: the extra 32 = 2 × the 16 final events Notification handles |
| **Notification crash** (new) | killed after 5 new notifications, 19 orders PENDING at the kill; 30 accepted; restart 7.3 s; 16 CONFIRMED, 14 PAYMENT_FAILED. The restarted service logged **2 real redeliveries** (`Duplicate OrderConfirmed …` and `Duplicate OrderCancelled … ignored`): it had committed them but died before committing the Kafka offsets. Checker rule 5 OK: 123 orders, **123 notifications** |
| All other proof tests | flash sale, outbox crash, Payment / Inventory / Order crashes: all passed; checker (rules 1–5) OK after each, notifications = orders every time |
| Checker self-test | now also deletes a notification → rule 5 reported → restored |

**Full build** (`./mvnw clean install`, from scratch): **73 tests, 0 failures**: Order 26, Inventory 14, Payment 11,
Notification 8, end-to-end 14 (`ProofIT` 151.1 s, `SagaEndToEndIT` 95.5 s). In that run the Notification crash hit a
different moment: killed after 5 notifications with 22 orders PENDING; 16 CONFIRMED, 14 PAYMENT_FAILED; this time
**no** redelivery (all 32 duplicates the Notification log shows in that run are from the replay test). The replay
again compared 16 orders and 16 notifications: identical. As in M5, whether a crash causes a redelivery depends on
timing: it happened in one of the two runs.

**I tested the tests** (broke code on purpose, ran `NotificationServiceTest`, restored):
- **inbox check disabled** (every event treated as new) → 2 tests failed, but on the *outcome label*:
  `expected: DUPLICATE_EVENT but was: ALREADY_NOTIFIED`. Still only one notification each time: the business check
  caught every duplicate (same lesson as M4: one broken layer alone doesn't produce a duplicate);
- **inbox and business check both disabled** → 3 tests errored with `DataIntegrityViolationException`: the same event
  hit `uk_notifications_event_id`, a different event hit `uk_notifications_order_type`. Even with both code layers
  gone, **no second notification was stored**; in production the listener would throw, Kafka would retry, and the
  record would end in the DLT.

## 6. Trade-offs to discuss

- **Simulated sending.** "Email" = a row + a log line, in our transaction. Real sending is an external call that can't
  join a DB transaction; exactly-once is then impossible end to end, so you'd aim for "at least once, deduplicated by
  an idempotency key at the provider".
- **Business check + unique key** vs inbox only: protects against upstream bugs; cost: a read per event, and the rule
  "one notification of each type per order" must be revisited if a type can legitimately repeat (e.g. reminders).
- **Its own consumer group on `order.events`**: Notification gets every event independently and can lag or crash
  without affecting the saga. Cost: it also receives every `OrderCreated` and skips it (D5).
- **`X-Customer-Id` header** until M7: anyone can read anyone's notifications by sending another id. The gateway with
  JWT (M7) replaces it.
- **Text built at write time** (stored message) vs at read time (store type + data, render later): simple, and the
  customer sees exactly what was "sent"; cost: changing wording doesn't change old notifications, no translations.
- **No cleanup**: notifications and `processed_events` grow forever (as in the other services).

## 7. What does not work yet

- No real email/SMS provider, no retry or bounce handling for delivery.
- No notification for intermediate steps (e.g. "refund done" from `PaymentRefunded`); only final order states.
- Read-your-own-notification has no auth until M7; no pagination beyond `limit` (no cursor).
- Notifications aren't shown anywhere yet (UI in M8).

## Topics to teach me from this milestone

1. Fan-out with consumer groups: one topic, several independent services.
2. Idempotent consumers in depth: inbox vs business check vs unique keys; which bug each one stops.
3. Side effects outside the database (email): why exactly-once is impossible and what idempotency keys do.
4. Leaf services: availability of the saga vs freshness of notifications.
5. Component scanning a shared library selectively; costs of loading unused components.
6. Testing concurrency: start gates, and what "the primary key serialises them" means in MySQL InnoDB.
7. Breaking one layer at a time: reading *where* a test fails, not just *that* it fails.

Start with a 5-line summary of M6, then topic 1.
