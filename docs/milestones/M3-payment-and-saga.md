# Concord — Milestone M3: Payment service and the full saga

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0, M1 and M2 yet,
> paste those first.

---

You are my backend engineering tutor. Below is a description of milestone **M3** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Kafka / Spring Data JPA / Hibernate / MySQL 8.4 / MySQL Connector/J specifics matter, tell me to check the
official docs rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Spring Boot services talking through Kafka with a **choreography
saga**; every order must end `CONFIRMED` or `CANCELLED`, with stock and money reconciling. After M2, Order publishes
`OrderCreated` through a transactional outbox, and Inventory reserves stock all-or-nothing and publishes
`StockReserved` / `StockRejected`. Orders still stayed `PENDING` forever, because nobody reacted to those events.

## What M3 delivered

1. The **Payment service** (port 8083, its own `payment_db` and MySQL user): simulated wallets; charges on
   `StockReserved`; refunds or leaves a **cancellation marker** on `OrderCancelled`.
2. **Order** now finishes the saga: `StockRejected` / `PaymentFailed` → `CANCELLED`, `PaymentSucceeded` →
   `CONFIRMED`, and it publishes `OrderConfirmed` / `OrderCancelled`. It retries on optimistic-lock conflicts.
3. **Inventory** reacts to the final state: `OrderConfirmed` → reservation `COMMITTED`; `OrderCancelled` → stock given
   back, `RELEASED`, `StockReleased` published; or a `CANCELLED` marker if no reservation exists yet.
4. Read endpoints for demos and tests: `GET /balances/{customerId}`, `GET /payments/{orderId}` (Payment),
   `GET /reservations/{orderId}` (Inventory).
5. A new **`e2e-tests`** module that starts the three real service jars against one MySQL and one Kafka container.
6. A **bug from M2 found and fixed**: duplicate detection (`ProcessedEvents`) didn't detect duplicates (section 6).

**"Done when"** (roadmap): happy path and both failure paths pass end-to-end tests. ✅ Achieved (section 7).

## 1. The flows

Happy path (live run, order of 2 hoodies for `cust-alice`):
```
POST /orders ─► Order: PENDING ─OrderCreated─► Inventory: reserve (hoodies 10 → 8) ─StockReserved─► Payment: charge 3998.00
                                                                                                       │ PaymentSucceeded
Inventory: reservation COMMITTED ◄─OrderConfirmed─ Order: CONFIRMED ◄──────────────────────────────────┘
```

Payment failed (live run, `cust-bob` has 1000.00, a hoodie costs 1999.00). Real timestamps from Kafka:
```
30.00 s  order.events      OrderCreated
30.51 s  inventory.events  StockReserved   (hoodie reserved)
30.72 s  payment.events    PaymentFailed   INSUFFICIENT_FUNDS
30.93 s  order.events      OrderCancelled  PAYMENT_FAILED      ← the single compensation trigger (D6)
31.10 s  inventory.events  StockReleased   hoodie-grey × 1     (stock back)
```
About 1.1 s end to end; most of it is the outbox poller (every 500 ms) at each hop (decision D4's cost).

Out of stock:
```
OrderCreated ─► Inventory: StockRejected ─► Order: CANCELLED (OUT_OF_STOCK) ─OrderCancelled─►
     Inventory: reservation was REJECTED → nothing to release
     Payment:   never saw StockReserved → stores a CANCELLED_BEFORE_CHARGE marker (see section 4)
```

Each service's handler is one local transaction:
```
listener (checks eventType header, skips the rest) ─► service method, ONE transaction:
    1. ProcessedEvents.firstTime(eventId)?          no → duplicate, stop
    2. read own state (order / reservation / payment)
    3. change it (atomic UPDATE for money and stock)
    4. OutboxWriter.append(next event)
  COMMIT ─► Kafka offset committed (ack mode RECORD)
```

## 2. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `payment_db`: `customer_balances` (`CHECK balance >= 0`), `payments` (PK `order_id`), `outbox`, `processed_events` | one row per order Payment has seen; statuses `CHARGED`, `FAILED`, `REFUNDED`, `CANCELLED_BEFORE_CHARGE` | a primary key as a business guarantee ("at most one charge per order") |
| `db/seed/V1_1__seed_demo_balances.sql` | `cust-alice` 50000.00, `cust-bob` 1000.00, `cust-broke` 0.00 (INR) | demo data kept out of real migrations |
| `CustomerBalanceRepository.tryCharge` | `UPDATE … SET balance = balance - ? WHERE customer_id = ? AND balance >= ?` → 1 = charged, 0 = not | the same atomic conditional UPDATE as stock (D2), applied to money |
| `PaymentService.handleStockReserved` | marker or earlier payment exists → skip; else charge → `PaymentSucceeded`, or `PaymentFailed` (`INSUFFICIENT_FUNDS` if the customer exists, else `UNKNOWN_CUSTOMER`) | telling failure reasons apart after a 0-row UPDATE |
| `PaymentService.handleOrderCancelled` | `SELECT … FOR UPDATE` on the payment; `CHARGED` → refund + `PaymentRefunded`; none → marker; other → nothing | pessimistic locking read; compensation |
| `PaymentEventsListener` | one `@KafkaListener` on `inventory.events` + `order.events`, dispatch by header | one consumer group reading two topics |
| `OrderSagaService` | `StockRejected`/`PaymentFailed` → `CANCELLED`, `PaymentSucceeded` → `CONFIRMED`, + outbox event; uses a `TransactionTemplate` in a retry loop (3 attempts) on `OptimisticLockingFailureException` | optimistic locking (`@Version`) and its retry path |
| `SagaOutcome` | `APPLIED`, `DUPLICATE`, `IGNORED_FINAL`, `UNKNOWN_ORDER` | making handler decisions observable in tests |
| `SagaEventsListener` (Order) | listens to `inventory.events` + `payment.events`; reads the envelope with a generic JSON payload | consumers only parse what they need |
| `ReservationService.handleOrderConfirmed/Cancelled` | `RESERVED → COMMITTED`; `RESERVED → RELEASED` with stock given back in product-id order; marker if no reservation | compensation; same lock order as reserving |
| Inventory `V2__reservation_marker_columns_nullable.sql` | a marker has no amount/currency (`OrderCancelled` doesn't carry them) | never edit an applied migration; add a new one |
| `messaging`: `KafkaErrorHandlingConfig`, `EventRecords` | moved from Inventory into the shared module: same retry/backoff for all three services | shared infrastructure code |
| `processed_events.duplicate_count` + new query | fixes duplicate detection (section 6) | affected-rows semantics in MySQL |
| `e2e-tests` module (`ConcordStack`, `SagaEndToEndIT`) | runs `java -jar` for each service against Testcontainers MySQL (with the project's own init script: one DB + user per service) and Kafka; tests only use HTTP APIs | black-box end-to-end testing; Failsafe vs Surefire |

## 3. The race rules, and how each is handled

Events of one order arrive in order **within one topic** (same key → same partition), but there is **no order between
topics**. Payment reads `StockReserved` (from `inventory.events`) and `OrderCancelled` (from `order.events`), so for one
order they can be handled at the same moment on two threads.

| Race | Rule in code |
|---|---|
| Charge first, then `OrderCancelled` | cancel finds `CHARGED` → refund, `REFUNDED`, `PaymentRefunded` |
| `OrderCancelled` first, then `StockReserved` | cancel stores `CANCELLED_BEFORE_CHARGE`; the charge sees the row and skips |
| Both at the same moment | the cancel's `SELECT … FOR UPDATE` either waits for the charge's commit (then refunds), or locks the empty slot first (then the charge's insert of its `payments` row fails with a duplicate key). The failing transaction rolls back **entirely**, the debit included, and the Kafka error handler retries it; the retry sees the marker |
| `OrderCancelled` reaches Inventory before `OrderCreated` | `CANCELLED` reservation marker; a later `OrderCreated` reserves nothing. In normal running this can't happen (both are on `order.events` with the same key, so they arrive in order). It matters when an `OrderCreated` was skipped after retries and is replayed later (M4 adds dead-letter replay) |
| Order changed by two transactions | `@Version`: the second commit fails; Order retries, sees a final state, ignores the event. In M3 the only real competitor is a second event for the same order; in M4 it's the timeout checker |
| Late `PaymentSucceeded` on a `CANCELLED` order | ignored and logged as a warning; Payment refunds because it also receives `OrderCancelled` |
| Same event twice | `processed_events` (now actually working, section 6) plus business-key checks behind it |

## 4. A surprise found by the end-to-end test: markers for every out-of-stock order

I first expected Payment to know nothing about an out-of-stock order. The end-to-end test showed a `payments` row
with `CANCELLED_BEFORE_CHARGE`. That is correct: Payment only receives `OrderCancelled`, and it cannot tell "stock was
rejected" apart from "the cancel overtook `StockReserved`". Storing the marker is the safe choice. **Cost:** one row per
out-of-stock order in `payment_db`, kept forever (no cleanup job yet). The alternative (Payment also reading
`StockRejected`) would add coupling and still need the marker for the timeout case.

## 5. Trade-offs to discuss

- **Optimistic lock in Order vs pessimistic lock in Payment.** Order's state machine lives in the entity, so `@Version`
  fits, but the loser needs a retry path. Payment's cancel path uses `SELECT … FOR UPDATE` because it must not decide
  "nothing to refund" while a charge for the same order is committing; cost: it holds a row (or gap) lock until commit.
- **In-process retry (Order) vs Kafka error-handler retry (Payment's duplicate key).** Order retries immediately
  because the winner has already committed; Payment relies on the shared backoff (1 s, 2 s, …), which is slower but
  needs no extra code. While a record is retried, its partition waits.
- **D6, one compensation trigger.** Everything is undone from `OrderCancelled`, so the order shows `CANCELLED` about
  0.2 s before the hoodie is back in stock (see the timestamps). The end-to-end tests wait for that.
- **Choreography's cost became visible:** to follow one order I had to read three topics (the trail in section 1).
  Correlation-id logging (M4) and the trace view (M9) address this.
- **End-to-end tests as separate processes.** Three Spring contexts in one JVM would collide (all three jars contain
  `application.yml` and `db/migration/V1__…`). Processes are realistic but slower: about 37 s for the 5 tests, plus
  container start-up, and they need the jars built first (`./mvnw verify`; `./mvnw test` skips them).
- **Simulated money:** single currency (INR); the charge doesn't compare currencies.

## 6. Bug found in M2's code (and fixed)

M2's `ProcessedEvents.firstTime` ran `INSERT … ON DUPLICATE KEY UPDATE event_id = event_id` and treated "1 row" as new
and "0 rows" as duplicate. MySQL reports 0 for such a no-op update **only without the `CLIENT_FOUND_ROWS` flag**, and
MySQL Connector/J sets that flag by default (`useAffectedRows=false`). So a duplicate also returned **1** and looked
new. M2's duplicate tests still passed because a second check caught it: the reservation's primary key ("order already
has a reservation"). In Order there is no such second check for a confirmed order: M3's test "same `PaymentSucceeded`
twice" failed with `expected: DUPLICATE but was: IGNORED_FINAL`.

Fix: the duplicate path now really changes something, `ON DUPLICATE KEY UPDATE duplicate_count = duplicate_count + 1`.
MySQL reports a real update as 2 rows whatever the flag, so `1` = new, `2` = duplicate. The counter also shows how often
Kafka redelivers. New migration `V3__processed_events_duplicate_count.sql` in Order and Inventory (their earlier
migrations were already applied); Payment's V1 has the column from the start. A new test checks the inbox on its own
(true, then false, `duplicate_count = 1`). Lesson: a test that passes for the wrong reason (a second safety net) hides
bugs in the first one.

## 7. Tests (47, all passing on `./mvnw clean verify`)

Order 20 (7 state machine, 7 outbox from M1, 6 saga), Inventory 12 (7 from M2, 5 compensation), Payment 10,
end-to-end 5. All integration tests use real MySQL 8.4 and Kafka 4.4 (Testcontainers).

| Test | Result |
|---|---|
| **E2E happy path:** `cust-alice` orders 2 caps | `CONFIRMED`, stock −2, reservation `COMMITTED`, payment `CHARGED` 998.00, balance −998.00 |
| **E2E out of stock:** 51 T-shirts when 50 exist | `CANCELLED OUT_OF_STOCK`, stock unchanged, reservation `REJECTED`, Payment marker, balance unchanged |
| **E2E payment failed:** `cust-broke` orders a hoodie | `CANCELLED PAYMENT_FAILED`, payment `FAILED INSUFFICIENT_FUNDS`, reservation `RELEASED`, stock back to before |
| E2E unknown customer | `PAYMENT_FAILED`, `UNKNOWN_CUSTOMER`, stock released |
| E2E flash sale: 8 orders at once for 5 sneakers | exactly 5 `CONFIRMED`, 3 `CANCELLED`, stock 0, balance down by exactly 5 × 2499.00 |
| Payment: 20 concurrent charges of 100.00 on a 1000.00 balance | exactly 10 `CHARGED`, 10 `FAILED`, balance 0.00 |
| Payment: charge and cancel racing, 30 orders, 16 threads | balance ends exactly where it started; every order `REFUNDED` (with `PaymentSucceeded` + `PaymentRefunded`) or marker (no events). In the run: 29 markers, 1 charge-then-refund, and real duplicate-key collisions that were retried |
| Payment: cancel before `StockReserved` | marker; later charge skipped; no events |
| Payment: duplicate charge / duplicate refund; refund after failed payment | charged once / refunded once / nothing |
| Order: each of the three outcomes; duplicate; late payment on `CANCELLED` | correct state + one outbox event; duplicate → `DUPLICATE`; late → `IGNORED_FINAL`, no event |
| **Order: version race** | a transaction cancels the order (TIMEOUT) and holds the row lock; the payment handler reads `PENDING`, blocks, loses the version check, logs "retrying (attempt 2)", re-reads, returns `IGNORED_FINAL`; its `OrderConfirmed` was rolled back |
| Inventory: confirm, release (+ duplicate), marker then `OrderCreated`, cancel after rejection, inbox alone | as described in section 3 |

**I tested the tests** by breaking code on purpose, then restoring it:
- removed `AND balance >= :amount` → the concurrent-charge test failed: MySQL rejected the statement with
  "Check constraint 'chk_customer_balances_balance' is violated";
- made Payment ignore an existing marker → both marker tests failed; in the race test the customer ended with
  **7300.00 instead of 10000.00** (27 cancelled orders charged and never refunded);
- set Order's retry attempts to 1 → the version-race test failed with `ObjectOptimisticLockingFailureException`;
- removed the "give stock back" line in Inventory's cancel handler → the compensation test failed (`expected: 10`) and
  the **end-to-end** payment-failed test failed too.

**Live run** (Docker Compose MySQL + Kafka, the three services started from their jars): orders through
`POST localhost:8081/orders`: Alice 2 hoodies → `CONFIRMED`; Bob 1 hoodie → `CANCELLED PAYMENT_FAILED`, hoodie released;
Alice 6 sneakers → `CANCELLED OUT_OF_STOCK`; Bob 1 cap → `CONFIRMED`. Balances 50000.00 → 46002.00 and 1000.00 → 501.00;
hoodies 10 → 8, caps 30 → 29, sneakers 5 → 5. No errors or warnings in the logs. The three orders left `PENDING` from
M2's live run were also resolved when the new consumer groups read the old events from the beginning: two
`PAYMENT_FAILED` (customer `demo-user` has no wallet) and one `OUT_OF_STOCK`. Kafka still held events whose rows were
no longer in `inventory_db` (from M2's development), so Inventory stored cancellation markers for two of them: the
marker path on real data. Zero orders remained `PENDING`.

## 8. What does not work yet

- **Stuck orders:** if any service is down long enough, or a record is skipped after 5 minutes of retries, the order
  stays `PENDING`. The timeout checker (cancel after `order.pending-timeout`, then refund) is M4.
- **Skipped records are only logged;** dead-letter topics (`<topic>.DLT`) and replay come in M4.
- **Correlation ids** travel in every event but aren't in the log lines yet (M4).
- Markers and `processed_events` rows are never cleaned up.
- One currency; no authentication on the read endpoints (`X-Customer-Id` until M7).

## Topics to teach me from this milestone

1. Choreography saga end to end: who reacts to what, and why `OrderCancelled` is the single compensation trigger.
2. Ordering guarantees in Kafka: per partition (same key) yes, across topics no. What that forces you to handle.
3. Compensation vs rollback: why a distributed system "undoes" with new events instead of a transaction.
4. Cancellation markers (a tombstone written before the thing it cancels exists).
5. Optimistic locking (`@Version`): how the conflict is detected, and designing the retry.
6. Pessimistic locking reads (`SELECT … FOR UPDATE`) in InnoDB, including gap locks on a missing row.
7. Atomic conditional UPDATE for money, and `CHECK` constraints as defence in depth.
8. Idempotent consumers, and the affected-rows / `CLIENT_FOUND_ROWS` trap I hit.
9. Consumer groups reading two topics; what `auto-offset-reset: earliest` did to old events in my live run.
10. Testing distributed flows: service-level tests vs black-box end-to-end tests; Surefire vs Failsafe; breaking code
    on purpose to prove a test can fail.

Start with a 5-line summary of M3, then topic 1.
