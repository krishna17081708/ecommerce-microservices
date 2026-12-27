# Concord — Milestone M1: Order service and transactional outbox

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0 yet, paste
> `M0-design-and-setup.md` first.

---

You are my backend engineering tutor. Below is a description of milestone **M1** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every line in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Boot 4 / Spring Kafka / Jackson 3 / Testcontainers 2 specifics matter, tell me to check the official docs rather
than guessing.

## Context

Concord is an event-driven e-commerce order system: Spring Boot services (Order, Inventory, Payment, …) talking through
Kafka with a choreography saga. Every order must end `CONFIRMED` or `CANCELLED`. M0 fixed the design and set up Docker
Compose (MySQL 8.4, Kafka 4.4 in KRaft mode) and a Maven multi-module skeleton (Spring Boot 4.2.1, Java 21).

## What M1 delivered

The **Order service**: it accepts orders, stores them as `PENDING`, and reliably turns each new order into exactly one
`OrderCreated` event in Kafka using the **transactional outbox pattern**. Also the shared **event contracts**.

**"Done when"** (from the roadmap): an integration test with real MySQL and Kafka shows that an order produces exactly
one Kafka event, even if the app stops between saving the order and publishing the event. ✅ Achieved.

## 1. The problem the outbox solves

Naive approach: save the order in MySQL, then call `kafkaTemplate.send(...)`.
- Crash after the DB commit, before the send → order exists, **event lost forever** → Inventory never reserves, the
  order is stuck.
- Send first, then the DB commit fails → event exists for an order that **doesn't exist**.

There is no single transaction covering MySQL and Kafka. The outbox fixes this by writing the event **into MySQL, in
the same local transaction as the order**, and publishing it to Kafka later.

## 2. The request flow (POST /orders)

```
Client ──POST /orders {items:[{productId, quantity}]}, header X-Customer-Id
   │
   ▼
OrderController ──► OrderService.placeOrder()
   │
   │  STEP 1 — outside any transaction
   │    • reject duplicate product ids (400)
   │    • ONE call to Inventory: GET /products?ids=...   (unknown product → 422, Inventory down → 503)
   │    • build order lines with name + price SNAPSHOT; check all prices use one currency
   │
   │  STEP 2 — one local MySQL transaction (TransactionTemplate)
   │    • INSERT orders (status PENDING, total computed from lines — never from the client)
   │    • INSERT order_items
   │    • INSERT outbox (event OrderCreated as JSON, unpublished)
   │    COMMIT  → all three or none
   ▼
201 Created, body {orderId, status: "PENDING", ...}, header X-Correlation-Id

… later, every 500 ms …

OutboxScheduler ──► OutboxPublisher.publishBatch()  (one transaction)
    1. SELECT … FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
    2. send all rows to Kafka topic order.events (key = orderId, header eventType); wait for Kafka acks
    3. UPDATE published_at = now; COMMIT
```

Why step 1 is outside the transaction: a network call inside a transaction holds a DB connection (and possibly locks)
for as long as Inventory takes to answer.

## 3. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `events` module: `EventEnvelope<P>` record | `eventId`, `eventType`, `eventVersion`, `orderId`, `correlationId`, `occurredAt`, `payload`; validates required fields | event envelope, contracts shared between services |
| 9 payload records (`OrderCreated`, …) + `Topics`, `EventTypes` | plain Java records, no Spring | Java records, shared kernel (and its cost: all services depend on one module) |
| Flyway `V1__create_order_tables.sql` | tables `orders`, `order_items`, `outbox`, `processed_events`; `CHECK` constraints on status, quantity, price | schema migrations; defence in depth in the database |
| `OrderStatus` enum | allowed moves: `PENDING → CONFIRMED`, `PENDING → CANCELLED`; final states allow nothing | state machine in one place |
| `Order` entity | `confirm()`, `cancel(reason)` go through the state machine, else `IllegalOrderTransitionException`; `@Version` column | rich domain model; **optimistic locking** (second concurrent commit fails instead of overwriting) |
| `OrderLine` (`@Embeddable`, `@ElementCollection`) | product id, name, unit price, quantity | price snapshot |
| `OrderService` | the two-step flow above, `TransactionTemplate` for step 2 | transaction boundaries |
| `InventoryProductCatalog` (`RestClient`) | `GET /products?ids=a,b`, 2 s connect/read timeouts; errors → `CatalogUnavailableException` | synchronous call + timeouts; fail fast |
| `OutboxWriter` | serializes the envelope to JSON (Jackson 3) and saves an outbox row; `@Transactional(propagation = MANDATORY)` | MANDATORY = refuses to run without an open transaction, so an event can never be saved on its own |
| `OutboxRepository.lockUnpublished` | native query with `FOR UPDATE SKIP LOCKED` | row locks; SKIP LOCKED lets several instances publish in parallel without sending the same row twice at the same time |
| `OutboxPublisher` | sends the batch, waits once for all acks (with a 10 s timeout), then marks rows published; any failure → exception → rollback → rows stay unpublished | at-least-once publishing; crash between send and mark = **duplicate, never loss** |
| `OutboxScheduler` | `@Scheduled` every 500 ms; drains full batches; logs and retries on failure; can be switched off by property | why it's a separate class: `@Transactional` only works through the Spring proxy (self-invocation pitfall) |
| Kafka producer config | `acks=all`, `enable.idempotence=true` | durability; the broker removes duplicates caused by the producer's own retries (not duplicates caused by the outbox) |
| `OrderController` | `POST /orders` → 201; `GET /orders/{id}` → 200 only for the owner, otherwise 404 | 404 instead of 403 so others can't learn which order ids exist |
| `ApiExceptionHandler` | RFC 9457 problem-details JSON: 400, 404, 422, 503 | consistent error responses |
| `X-Correlation-Id` | taken from the request or generated; stored in the event; returned in the response | tracing one request across services |

## 4. Important trade-offs to discuss

- **At-least-once:** the publisher can send an event twice (crash after Kafka acks, before `published_at` is
  committed). That's accepted on purpose; consumers must be idempotent (M3/M4).
- **Locks held while waiting for Kafka:** the publisher's transaction keeps rows locked and a DB connection busy until
  Kafka acks (max 10 s). Cost of simplicity; a small batch keeps it short.
- **Ordering:** rows are sent in id order with an idempotent producer, so events with the same key keep their order.
  With several service instances and SKIP LOCKED, two instances could in theory publish different events of the same
  order out of order — acceptable here because each order has few events far apart in time.
- **Dependency on Inventory at creation:** no new orders while Inventory is down (503). Alternative: keep a local copy
  of products updated by events (stale data, more code).
- **Optimistic vs conditional UPDATE for the timeout race:** M0's doc proposed a conditional UPDATE; M1 chose
  `@Version` because the state machine lives in the entity. Cost: the losing transaction needs a retry path (built in
  M3/M4).

## 5. Tests (all passing: 14)

Run with `./mvnw -pl order-service -am test`. Integration tests use **Testcontainers**: real MySQL 8.4 and Kafka 4.4
in throwaway Docker containers, wired in with `@ServiceConnection`. The background poller is switched off in tests so
each test controls exactly when publishing happens. Inventory is replaced by a Mockito stub (`@MockitoBean`).

| Test | What it proves |
|---|---|
| 7 state machine unit tests | totals computed from lines; `CONFIRMED → CANCELLED` and `CANCELLED → CONFIRMED` rejected; empty order rejected |
| order saved with one unpublished outbox row | order + event written together; event not yet sent |
| **event saved before a stop is published exactly once afterwards** | the M1 goal: after "restart" the publisher sends it; running the publisher twice still leaves exactly 1 Kafka message, with correct key, `eventType` header, envelope fields and payload |
| order and event roll back together | a rolled-back transaction leaves neither the order nor the event |
| outbox writer refuses to run outside a transaction | `IllegalTransactionStateException` |
| Inventory down → 503 and nothing saved | failure leaves no partial data |
| invalid requests rejected | unknown product 422; duplicate product, empty items, quantity 0, missing customer header → 400 |
| customers see only their own orders | owner 200, anyone else 404 |

**I tested the test:** I temporarily made the publisher send every event twice; the exactly-once test failed with
"expected size 1 but was 2", proving it really detects duplicates. Then I restored the code.

**Honest limit:** the "stop" in the test means the publisher never ran; the JVM was not actually killed. Real
kill-the-process tests come in M5.

## 6. What does not work yet

- Starting the app and calling `POST /orders` returns 503, because Inventory's `GET /products` endpoint is built in M2.
- Nothing consumes `OrderCreated` yet (M2), and the order never leaves `PENDING` (M3).
- `processed_events` exists but is unused until Order starts consuming events (M3).

## Topics to teach me from this milestone

1. The dual-write problem and the transactional outbox (vs. CDC with Debezium).
2. Transaction boundaries in Spring: `@Transactional`, `TransactionTemplate`, propagation (`REQUIRED` vs `MANDATORY`),
   the self-invocation proxy pitfall.
3. `SELECT … FOR UPDATE SKIP LOCKED` in MySQL/InnoDB.
4. Kafka producer: keys and partitions, `acks=all`, idempotent producer, what "idempotent producer" does NOT cover.
5. At-least-once vs exactly-once, and why consumers must be idempotent.
6. Optimistic locking with `@Version` vs pessimistic locking vs conditional UPDATE.
7. State machines in a domain model.
8. Price snapshots and why the client never sends prices.
9. REST design: 201 + Location, 404 vs 403, problem details, timeouts on outgoing calls.
10. Testcontainers and `@ServiceConnection`; how to "test the test" (deliberately breaking code).

Start with a 5-line summary of M1, then topic 1.
