# Concord — Milestone M2: Inventory service and stock reservation

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0 and M1 yet, paste
> those first.

---

You are my backend engineering tutor. Below is a description of milestone **M2** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Kafka / Spring Boot 4 / MySQL 8.4 specifics matter, tell me to check the official docs rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Spring Boot services talking through Kafka with a choreography
saga; every order must end `CONFIRMED` or `CANCELLED`. After M1, the Order service saves `PENDING` orders and
reliably publishes `OrderCreated` to the `order.events` topic through a transactional outbox.

## What M2 delivered

1. A shared **`messaging` module**: the outbox code moved out of Order so every service reuses it, plus a new
   **inbox** helper for duplicate detection (`ProcessedEvents`).
2. The **Inventory service**:
   - a product catalogue API (`GET /products`, `GET /products?ids=a,b`, `GET /products/{id}`), which the Order service
     calls to price orders, so `POST /orders` now works for real;
   - a **Kafka consumer** for `OrderCreated` that reserves stock **all-or-nothing**, without overselling, and publishes
     `StockReserved` or `StockRejected` to `inventory.events` through its own outbox.
3. A bug found and fixed while testing live: money changed format inside the outbox (details in section 6).

**"Done when"** (roadmap): a concurrent test on the last units shows 0 oversold. ✅ Achieved.

## 1. The flow

```
order.events ──OrderCreated──► OrderEventsListener (consumer group "inventory-service", 3 threads)
                                   │  header eventType != OrderCreated → skip (handled from M3)
                                   ▼
                       ReservationService.handleOrderCreated   ── ONE MySQL transaction ──
                         1. ProcessedEvents.firstTime(eventId)?   no → duplicate, stop
                         2. reservation row for this order exists? yes → stop
                         3. items merged and SORTED by product id
                         4. for each item:
                              UPDATE products SET available = available - q
                              WHERE id = ? AND available >= q          → 1 row = taken, 0 rows = short
                         5a. nothing short → reservation RESERVED + outbox StockReserved(customerId, total, currency)
                         5b. something short → give back what was taken, reservation REJECTED
                                               + outbox StockRejected("INSUFFICIENT_STOCK", shortProductIds)
                       COMMIT
                                   │
                                   ▼
                       Kafka offset committed (ack mode RECORD)

… every 500 ms: outbox publisher → inventory.events (key = order id)
```

Live run against Docker (real services, real Kafka): an order for 2 hoodies → stock 10 → 8, `StockReserved` in
Kafka; an order for 6 sneakers when 5 exist → `StockRejected` naming `sneakers-flash`, stock unchanged. The orders
themselves stay `PENDING`: Order starts reacting to these events in M3.

## 2. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `messaging` module (`dev.concord.messaging.outbox`, `.inbox`) | outbox writer/publisher/scheduler + `ProcessedEvents`; services scan `dev.concord` to pick them up | shared library vs copy-paste; cost: all services depend on one module and upgrade together |
| `ProcessedEvents.firstTime(eventId, type)` | `INSERT … ON DUPLICATE KEY UPDATE event_id = event_id`; returns true only the first time; `Propagation.MANDATORY` | idempotent consumer: "check + apply + record" in one transaction; why not `INSERT IGNORE` (it hides other errors) |
| Flyway `V1__create_inventory_tables.sql` | `products` (`CHECK available >= 0`), `reservations` (PK = order id), `reservation_items`, `outbox`, `processed_events` | database constraints as the last line of defence |
| `db/seed/V1_1__seed_demo_products.sql` | 5 demo products, in a separate Flyway location | keeping demo data out of production migrations |
| `ProductRepository.tryTake` / `giveBack` | atomic conditional UPDATE; returns rows changed | preventing lost updates without SELECT-then-UPDATE |
| `ReservationService` | the flow above; all-or-nothing; sorted lock order | transactions, lock ordering vs deadlocks |
| `Reservation` entity + `ReservationStatus` | RESERVED, REJECTED (now); COMMITTED, RELEASED, CANCELLED (M3) | per-service state |
| `OrderEventsListener` | `@KafkaListener` on `order.events`; checks the `eventType` header before parsing | one topic carrying several event types (decision D5) |
| `KafkaErrorHandlingConfig` | `DefaultErrorHandler`: exponential backoff 1 s → 30 s for up to 5 min; bad JSON not retried | retries, poison messages; known gap: after retries the record is only logged (dead-letter topic comes in M4) |
| `application.yml` | `group-id: inventory-service`, `auto-offset-reset: earliest`, `ack-mode: record`, `concurrency: 3`, `isolation.level: read_committed` | consumer groups, offsets, partitions vs threads |
| `ProductController` | `GET /products?ids=` used by Order; unknown ids left out; max 50 ids | service-to-service read API |

## 3. Why the atomic conditional UPDATE prevents overselling

Naive version: `SELECT available` → check in Java → `UPDATE available = available - 1`. Two transactions can both read
`1`, both pass the check, and both subtract → **oversold** (lost update).

`UPDATE products SET available = available - ? WHERE id = ? AND available >= ?` does the check and the change in one
statement while InnoDB holds the row lock, so the second transaction waits, then sees `0` and changes 0 rows.
Alternatives: `SELECT … FOR UPDATE` (pessimistic: correct but locks for longer), optimistic version column (correct but
under a flash sale most attempts conflict and retry).

## 4. Why items are sorted (deadlocks)

Order A takes `hoodie` then wants `cap`; order B takes `cap` then wants `hoodie` → each waits for the other → MySQL
detects a **deadlock** and kills one transaction. Sorting items by product id means every transaction locks rows in the
same order, so this cycle can't form (the same lock-ordering idea as transfers in my wallet project).

## 5. Tests (Inventory: 7, Order: 14 — all passing)

| Test | Result |
|---|---|
| **Flash sale:** 50 orders × 1 unit for a product with 10 units, started together on 16 threads | exactly 10 RESERVED, 40 REJECTED, stock 0, 50 outcome events (10 `StockReserved`) |
| **Deadlock:** 40 two-item orders, half listing A then B, half B then A, 16 threads | all 40 RESERVED, no deadlock, A and B both 100 → 60 |
| Partly available order (X ok, Y out of stock) | REJECTED, X's stock given back, `StockRejected` names Y |
| Same event delivered twice | reserved once, stock taken once, one outbox row |
| `StockReserved` contents | amount, customer, correlation id carried for Payment |
| Through real Kafka: `OrderCreated` sent twice | one reservation, exactly one `StockReserved` in `inventory.events`, correlation id kept |
| Products API | requested ids returned, unknown ones skipped, 404 for a missing product |

**I tested the tests** by breaking the code on purpose, then restoring it:
- removed `AND available >= ?` → the flash-sale test failed; MySQL's `CHECK (available >= 0)` rejected the oversell
  ("Check constraint 'chk_products_available' is violated") — the database caught it even without the code's check;
- replaced the sorted map with an unsorted one → MySQL reported "Deadlock found when trying to get lock" and the
  deadlock test failed.

## 6. Bug found during the live run (and fixed)

The outbox `payload` column was MySQL's `JSON` type. MySQL re-parses JSON documents: it reorders keys and stores
numbers as floating point. A total of `3998.00` was published as `3998.0`. Tests hadn't caught it because they compared
amounts numerically. Fix: the column is now `MEDIUMTEXT` (exact bytes); Order got a new migration
`V2__outbox_payload_as_text.sql` (its V1 was already applied, and applied migrations must never be edited); Order's
test now checks the raw message contains `"totalAmount":3498.00`. Re-run live: Kafka received `3998.00`.

> **Correction found in M3:** `ProcessedEvents` as described in section 2 did **not** detect duplicates. With
> MySQL Connector/J's default settings, `ON DUPLICATE KEY UPDATE event_id = event_id` reports 1 row for a duplicate
> too. The duplicate tests above passed only because the reservation's primary key caught the repeat. M3 fixed it
> (`duplicate_count` column); see `M3-payment-and-saga.md`, section 6.

## 7. Trade-offs to discuss

- **One topic, many event types:** Inventory receives `OrderConfirmed`/`OrderCancelled` it doesn't use yet and skips
  them by header.
- **Retries block the partition:** while one record is retried (up to 5 min), later events on that partition wait.
  That keeps per-order ordering but delays other orders on the same partition.
- **Skipped after retries:** until M4, a record that keeps failing is logged and skipped — the order would get stuck
  `PENDING` (the timeout in M4 then cancels it). M4 adds a dead-letter topic.
- **Shared module:** less duplication, but services are now coupled through `messaging`.
- **Partial reservation handled by giving stock back** in the same transaction instead of savepoints: simple, and no
  one else ever sees the temporary decrement because the transaction hasn't committed.

## 8. What does not work yet

- Payment doesn't exist yet, so nothing consumes `StockReserved`; Order ignores `StockRejected`. Orders stay `PENDING`
  (M3).
- Cancellation markers, releasing stock on `OrderCancelled`, and committing reservations on `OrderConfirmed` are M3.
- Dead-letter topics and the stuck-order timeout are M4.

## Topics to teach me from this milestone

1. Kafka consumers: consumer groups, partitions vs listener threads, offsets, `auto-offset-reset`, ack modes.
2. At-least-once consumption and idempotent consumers; `processed_events` vs a business key (reservation PK).
3. Lost updates and the atomic conditional UPDATE; comparison with `FOR UPDATE` and optimistic locking.
4. InnoDB row locks and deadlocks; lock ordering.
5. All-or-nothing changes inside one transaction.
6. Retry with exponential backoff, poison messages, why some errors shouldn't be retried.
7. Database `CHECK` constraints as defence in depth.
8. Shared libraries in microservices: benefits and coupling.
9. Why MySQL's JSON type is wrong for storing money exactly; text vs JSON columns.
10. Concurrency testing: latches, thread pools, and proving a test can fail.

Start with a 5-line summary of M2, then topic 1.
