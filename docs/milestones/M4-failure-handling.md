# Concord — Milestone M4: Idempotency and failure handling

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M3 yet, paste
> those first.

---

You are my backend engineering tutor. Below is a description of milestone **M4** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Kafka 4 / Spring Boot 4 / SLF4J MDC / MySQL 8.4 specifics matter, tell me to check the official docs rather
than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory and Payment talk through Kafka in a
**choreography saga**; every order must end `CONFIRMED` or `CANCELLED`, with stock and money reconciling. After M3 the
full saga worked, every consumer was idempotent (`processed_events`, fixed in M3), and failed records were retried with
backoff. Three gaps were left: a record that kept failing was only **logged and skipped**; an order could stay
**`PENDING` forever** if a service was down; and logs couldn't be **followed across services**.

## What M4 delivered

1. **Dead-letter topics:** after retries run out (or at once, for records that can never succeed), the record goes to
   `<topic>.DLT` with the error in its headers, and the partition moves on.
2. **Stuck-order checker** (decision D3): orders `PENDING` longer than `concord.order.timeout.pending-timeout`
   (default 2 minutes) are cancelled with reason `TIMEOUT`; the usual `OrderCancelled` compensation releases stock and
   refunds any charge.
3. **Correlation id on every log line**, in all services, for HTTP requests and Kafka events; Order now stores the
   correlation id, so the timeout's `OrderCancelled` carries the original one.
4. **The replay proof**: an end-to-end test re-sends every record of all three topics twice and shows nothing changes.
5. Retry timings are configurable (`concord.kafka.retry.*`), so tests can push a failing record to the DLT in seconds.

**"Done when"** (roadmap): replaying every event twice changes nothing. ✅ Achieved (section 6).

## 1. What happens to a failing record now

```
listener throws
   │
   ├─ JacksonException / IllegalArgumentException (can never succeed) ──────────────┐
   │                                                                                │
   └─ anything else: retry the SAME record, pauses 1 s, 2 s, 4 s … ≤ 30 s, ≤ 5 min ──┤ still failing
                     (the partition waits: per-order ordering kept)                  ▼
                                               DeadLetterPublishingRecoverer → <topic>.DLT
                                               same partition number, key, value, headers
                                               + kafka_dlt-exception-fqcn / -message / -original-topic /
                                                 -original-offset / -original-consumer-group …
                                               then the offset is committed and the partition moves on
```
If publishing to the DLT fails too (Kafka down), the original record keeps being retried: it's never silently dropped.

What a dead record means for the business: its order never gets the next step, so it stays `PENDING`, and the
**timeout checker cancels it** (section 2). DLT + timeout together keep the "every order ends final" guarantee.

## 2. The stuck-order checker

```
every 10 s (StuckOrderScheduler)
  OrderTimeoutService.cancelStuckOrders(now):
     ids = PENDING orders created before now − 2 min, oldest first, at most 100   (index on (status, created_at))
     for each id, ONE short transaction:
        reload; still PENDING? → cancel(TIMEOUT) + outbox OrderCancelled (with the order's stored correlation id)
        flush → version conflict? → catch, log, skip (the order was just confirmed; next round sees it final)
```

The race from the design table, now with both sides built:

| Who commits first | Result |
|---|---|
| `PaymentSucceeded` | the checker's `UPDATE … WHERE version = 0` matches 0 rows → optimistic-lock failure → its transaction (including the `OrderCancelled` outbox row) rolls back; the order stays `CONFIRMED` |
| the checker | the payment handler loses, retries (M3), sees `CANCELLED`, ignores the payment; Payment refunds because it also receives `OrderCancelled` |

Why each order gets its own transaction: one conflict mustn't undo the other 99 cancellations, and locks stay short.

## 3. Correlation ids in the logs

```
HTTP  POST /orders ─► CorrelationIdFilter (Order): X-Correlation-Id if safe (1–64 of [A-Za-z0-9._-]) else a new UUID
                       → MDC + request attribute + response header → stored in orders.correlation_id → OrderCreated
Kafka every record ─► CorrelationIdRecordInterceptor (shared, all services): MDC correlationId = envelope field,
                       orderId = record key; cleared after the record
log pattern (all services): "%5p [corr=%X{correlationId:-} order=%X{orderId:-}]"
```
Live run, one `grep corr=demo-m4-happy` over the three services' logs gave the whole saga:
`inventory Reserved stock → payment Charged 499.00 → order CONFIRMED → inventory reservation COMMITTED`.

## 4. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `KafkaErrorHandlingConfig` (messaging) | `DefaultErrorHandler` + exponential backoff + `DeadLetterPublishingRecoverer` with an **explicit** `<topic>.DLT` destination | retries vs dead-lettering; poison messages |
| `KafkaRetryProperties` | `concord.kafka.retry.initial-interval / multiplier / max-interval / max-elapsed` | configuration over hard-coded timings |
| DLT topics in `create-topics.sh` and test configs | 3 partitions each (a dead record keeps its partition number) | partition count must match |
| `OrderTimeoutService` + `StuckOrderScheduler` + `OrderTimeoutProperties` | section 2; scheduler can be switched off for tests | timeouts in sagas; why the work and the trigger are separate classes (Spring proxy, testability) |
| `OrderRepository.findIdsByStatusCreatedBefore` | JPQL with `Limit`, served by the M1 index `(status, created_at)` | batch processing; indexes for background jobs |
| Order `V4__orders_correlation_id.sql`, `Order.correlationId` | keeps the request's id for events Order sends later on its own | tracing across time, not just across services |
| `CorrelationIdFilter` | validates or creates the id, MDC, response header | input validation at the edge; log injection |
| `CorrelationIdRecordInterceptor`, `LogContext` | MDC per Kafka record, cleared afterwards | thread-local context with pooled threads |
| `EventReplay` + `SagaEndToEndIT` (e2e) | replay proof; timeout with Payment really killed | black-box proofs of system properties |

## 5. Trade-offs to discuss

- **Timeout length.** 2 minutes: too short cancels orders that were about to succeed (and causes refunds); too long
  keeps stock reserved and customers waiting. Tests use 15 s, the live demo 20 s.
- **Checker on every Order instance.** No leader election: two instances may try the same order; `@Version` lets one
  win; cost: wasted work and some "changed while timing it out" log lines.
- **Retries block the partition** for up to 5 minutes before a record is dead-lettered: ordering is kept, but other
  orders on that partition wait. Lower `max-elapsed` = faster unblocking, more records dead-lettered for short outages.
- **DLT, no replay tool yet.** Dead records can be read (Kafka UI, console consumer) but replaying them is manual until
  the admin view (M9). Replaying is safe because consumers are idempotent, and the cancellation markers stop a replayed
  `OrderCreated` / `StockReserved` from reserving or charging for an order that was already cancelled.
- **Correlation id parsed from the JSON body** in the interceptor (one more parse per record) instead of a Kafka
  header (would need a new outbox column in every service). Old orders (before M4) have no stored correlation id.
- **Plain-text log pattern, not JSON logs yet:** readable in a terminal; structured JSON logs for a log platform are a
  later step (Spring Boot has built-in structured logging; check the docs before relying on details).

## 6. Tests (58, all passing on `./mvnw clean install`)

Order 26 (7 state machine, 8 outbox/API, 6 saga, 5 timeout), Inventory 14 (4 Kafka flow, 5 compensation, 5
reservation), Payment 11 (10 saga, 1 dead letter), end-to-end 7. Real MySQL 8.4 and Kafka 4.4 via Testcontainers.

| Test | Result |
|---|---|
| **E2E replay ("done when")** | after all other e2e tests, all **62** records of the three topics re-sent **twice**, unchanged. The snapshot of every order (status, reason, version), product stock, reservation, balance, payment, and each service's outbox count was **identical**, for **16 orders**. Each service's `duplicate_count` rose by exactly 2 × the records it handles |
| **E2E timeout with a real outage** | Payment process killed → order placed → stock reserved → after 15 s `CANCELLED TIMEOUT`, reservation `RELEASED`, stock back → Payment restarted → payment ended `CANCELLED_BEFORE_CHARGE` in that run (the other allowed outcome is `REFUNDED`); balance unchanged |
| Poison record (not JSON) on `order.events` | in `order.events.DLT` with original `eventType` header and exception headers; a valid event with the same key sent right after was processed |
| Retryable failure that never succeeds (payment insert "Data too long") | retried with backoff, then in `inventory.events.DLT`; balance unchanged and no payment row (every attempt rolled back) |
| Log lines while handling an event | contain `[corr=<event's correlation id> order=<order id>]` (checked on captured output) |
| Timeout: old order / young + final orders / checker run twice | cancelled with original correlation id / untouched / one `OrderCancelled` |
| **Timeout vs confirm race** | a transaction confirms and holds the row; the checker reads `PENDING`, blocks, loses on version, logs "changed while timing it out", throws nothing; order stays `CONFIRMED`, no `OrderCancelled` |
| Late payment after timeout | `IGNORED_FINAL` |
| Unsafe `X-Correlation-Id` (65 chars) | replaced by a UUID; a safe one is stored with the order |
| All M1–M3 tests | still pass |

**Bug caught on the way:** the first DLT test failed: nothing arrived in `order.events.DLT`. The log showed the
producer looking for `order.events-dlt` (`UNKNOWN_TOPIC_OR_PARTITION`): **Spring Kafka 4's default DLT suffix is
`-dlt`**, not `.DLT`. Fix: the destination is now named explicitly in code, so a library default can't silently
change it.

**I tested the tests** (broke code on purpose, then restored):
- checker no longer catches the version conflict → the race test failed with `ObjectOptimisticLockingFailureException`;
- **`ProcessedEvents` made to treat every event as new → the replay test still passed.** The business-state checks
  ("order already has a reservation / a payment", "order already final") caught every duplicate: a second layer of
  idempotency. So that break alone doesn't prove the test can fail;
- **both layers broken** (inbox always "new" + Inventory skipping its "reservation exists" check) → the replay test
  failed: cap stock went 29 → 27 (the replays reserved the confirmed order twice more) and Inventory's outbox grew
  4 → 12 rows (new events sent).

**Live run** (Docker Compose, services from their jars; Order with a 20 s timeout for the demo): DLT topics created by
rerunning `kafka-init`; Order migrated to V4. (1) One order, correlation id `demo-m4-happy`, found in all three logs.
(2) Payment stopped → hoodie order reserved (stock 8 → 7) → `CANCELLED TIMEOUT` exactly 20 s later → `RELEASED`
(stock 8) → Payment restarted 20 s after that: marker stored, then "already has payment status
CANCELLED_BEFORE_CHARGE; not charging"; Alice's balance unchanged. (3) A hand-made non-JSON `OrderCreated` sent with
the console producer → Inventory "Giving up …" → record in `order.events.DLT` with `kafka_dlt-original-consumer-group:
inventory-service`. No other warnings or errors in the logs.

## 7. What does not work yet

- No tool to inspect or replay DLT records (admin view, M9); no alert when a record is dead-lettered.
- Logs are plain text, per service; no central log search yet.
- `processed_events`, markers and published outbox rows are never cleaned up.
- The proof tests with crashes in the middle of a flow (kill a service during N orders) are **M5**.

## Topics to teach me from this milestone

1. Poison messages: retryable vs non-retryable failures; why retries block a partition.
2. Dead-letter topics: what to store with a dead record, partition matching, replaying safely.
3. Timeouts in sagas: choosing the value, and how a timeout and a late success race.
4. Optimistic locking from both sides of a race; why the checker doesn't retry.
5. Background jobs: batching, indexes, running on several instances without leader election.
6. Correlation ids and MDC; thread-local context with thread pools; log injection.
7. Proving a property ("replay changes nothing") with a black-box test; snapshots; waiting for "quiet".
8. Defence in depth: two idempotency layers, and why a test that passes with one layer broken isn't a proof.
9. Library defaults that change between versions (the `-dlt` suffix).

Start with a 5-line summary of M4, then topic 1.
