# Concord — Milestone M0: design and setup

> **How to use this file:** paste everything below the line into ChatGPT.

---

You are my backend engineering tutor. Below is a description of milestone **M0** of my project **Concord**, which is
already built. Explain it to me so I can defend every part in an interview. Teach in this order: the big picture first,
then each section below one at a time. After each section, ask me **one** question and wait for my answer; if I'm wrong,
give a hint before the answer. For every decision, make me say its **cost** (my weak spot is naming only benefits).
Don't invent facts about my code: if something isn't described here, say you don't know rather than guessing. Where
tool versions matter (Spring Boot 4, Kafka 4, MySQL 8.4), point me to official docs instead of guessing.

## About me and the project

- I'm a computer science student building a backend project for my resume. I know Java, Spring Boot, JPA, MySQL,
  Flyway, transactions, row locks and idempotency keys from a previous wallet project.
- **Concord** is an event-driven e-commerce order system: independent Spring Boot services (Order, Inventory,
  Payment, later Notification, Auth, an API gateway and a frontend) that talk through **Kafka** events and coordinate
  each order with the **saga pattern**. Goal: every order ends `CONFIRMED` or `CANCELLED`, never stuck, with stock and
  money always reconciling — even when services crash or Kafka delivers duplicates.

## What M0 was for

M0 built no business features. It made the **decisions** that shape all later code, wrote them down, and set up the
**local infrastructure** and **project skeleton**. "Done" meant: `docker compose up` starts Kafka and all databases,
the project builds, and the design document is committed.

## 1. The overall flow I designed (choreography saga)

```
Client ─POST /orders─► Order: PENDING ─OrderCreated─► Inventory: reserve stock ─StockReserved─► Payment: charge
                                                                                                   │
Notification ◄─OrderConfirmed─ Order: CONFIRMED ◄───────────────PaymentSucceeded──────────────────┘
```

Failure paths:
- Not enough stock: Inventory → `StockRejected` → Order `CANCELLED` → `OrderCancelled`.
- Payment fails: Payment → `PaymentFailed` → Order `CANCELLED` → `OrderCancelled` → Inventory releases stock
  (`StockReleased`).
- Order stays `PENDING` too long (default 2 min): Order's timeout checker cancels it → `OrderCancelled` → Inventory
  releases stock, Payment refunds if it had already charged (`PaymentRefunded`).

## 2. The decisions (each with its cost)

| # | Decision | Chosen | Cost accepted |
|---|---|---|---|
| D1 | Saga style | **Choreography**: each service reacts to the previous event; no central coordinator | the flow is spread across services, harder to see and debug |
| D2 | Prevent overselling | **Atomic conditional UPDATE**: `UPDATE products SET available = available - ? WHERE id = ? AND available >= ?` | only works when the check fits in one SQL statement |
| D3 | Stuck orders | **Timeout cancel + compensation**, late payment → refund | more event paths to build and test; a too-short timeout cancels good orders |
| D4 | Publishing events | **Transactional outbox + polling publisher** (`FOR UPDATE SKIP LOCKED`) | publishing delay up to one poll; constant small DB load (CDC with Debezium would avoid it but adds a component) |
| D5 | Topics | **One topic per producing service**: `order.events`, `inventory.events`, `payment.events`; message key = order id | consumers receive event types they don't need and must skip them |
| D6 | Compensation trigger | **`OrderCancelled` is the single trigger** for releasing stock and refunding, whatever the reason | the order shows CANCELLED slightly before the stock is back |
| D7 | Prices | Order asks Inventory's catalogue **once at order creation** and stores a **snapshot** (name, price) | new orders fail (HTTP 503) while Inventory is down |
| D8 | Databases | **One MySQL server, one database + one MySQL user per service** | services share one server's failures and load (fine locally, separate servers in production) |
| D9 | Customer identity before auth exists | `X-Customer-Id` header | not secure; replaced by a gateway-verified token in M7 |

Delivery guarantee: **at-least-once** (an event may arrive twice, never zero times) + **idempotent consumers**
(processing it twice has the same effect as once) = "effectively once".

## 3. The races I designed for

| Race | Rule |
|---|---|
| Timeout and `PaymentSucceeded` hit the same order at once | only one state change can win (optimistic locking with a version column, decided in M1) |
| Payment charges, then `OrderCancelled` arrives | Payment refunds |
| `OrderCancelled` reaches Payment **before** `StockReserved` (different topics → no ordering between them) | Payment stores a **cancellation marker**; a later `StockReserved` for that order is skipped, never charged |
| `OrderCancelled` reaches Inventory before `OrderCreated` | Inventory stores a cancellation marker; a later `OrderCreated` reserves nothing |
| Same event delivered twice | `processed_events` table: check + apply + record in one local transaction |

## 4. The order state machine

```
PENDING ──► CONFIRMED (final)
   └──────► CANCELLED (final)
```
Everything else (e.g. `CONFIRMED → PENDING`, `CANCELLED → CONFIRMED`) is rejected.

## 5. Event design

Every Kafka message is a JSON **envelope**: `eventId` (UUID, for duplicate detection), `eventType`, `eventVersion`
(starts at 1), `orderId` (the saga id and the Kafka key), `correlationId` (traces one request across services),
`occurredAt`, `payload`. Nine event types: `OrderCreated`, `OrderConfirmed`, `OrderCancelled`, `StockReserved`,
`StockRejected`, `StockReleased`, `PaymentSucceeded`, `PaymentFailed`, `PaymentRefunded`.
Versioning rule: adding an optional field is safe; removing/renaming needs a new `eventVersion`.

## 6. Infrastructure that was set up (Docker Compose)

| Container | Details |
|---|---|
| `mysql` (MySQL 8.4) | host port **3307**; an init script creates `order_db`, `inventory_db`, `payment_db`, `notification_db`, `auth_db` and a user per service (`order_svc`, …) that can access **only its own database** — verified: `order_svc` gets "Access denied" on `inventory_db` |
| `kafka` (Apache Kafka 4.4, **KRaft mode**, no ZooKeeper) | one node acting as broker + controller; internal listener `kafka:9092` for containers, external `localhost:9094` for apps on my machine; topic auto-creation **disabled** |
| `kafka-init` | runs once: creates the 3 topics, 3 partitions each |
| `kafka-ui` (Kafbat UI) | web viewer at `localhost:8090` |

Passwords live in a git-ignored `.env` file; `.env.example` is the shared template.

## 7. Project skeleton

- **Maven multi-module** project (`dev.concord:concord-parent`, Spring Boot 4.2.1, Java 21) with the **Maven Wrapper**
  (`mvnw`): modules `events` (shared event contracts, no Spring), `order-service`, `inventory-service`,
  `payment-service`. Notification, Auth and Gateway are added later.
- Each service: Spring Web MVC, Data JPA, Flyway, Kafka, Validation, Actuator, MySQL driver, Testcontainers for tests.
  `ddl-auto: validate` (Flyway owns the schema), `open-in-view: false`.
- Ports: Order 8081, Inventory 8082, Payment 8083, (later) Notification 8084, Auth 8085, Gateway 8080.
- Git repository with `.gitattributes` forcing LF line endings on shell scripts (they run inside Linux containers).

## Topics to teach me from this milestone

1. Monolith vs microservices, and why "database per service".
2. Why not one transaction across services (two-phase commit and its costs).
3. Saga pattern: choreography vs orchestration; compensation vs rollback.
4. Kafka basics: topics, partitions, keys, consumer groups, KRaft; why the order id is the key.
5. At-least-once delivery + idempotent consumers.
6. Event design: envelope, event vs command, versioning.
7. Why the races in section 3 happen (no ordering across topics) and how markers solve them.
8. Docker Compose: listeners/advertised listeners in Kafka, healthchecks, volumes, init scripts.
9. One MySQL server vs one per service: what isolation I get and what I give up.

Start with a 5-line summary of M0 in plain language, then topic 1.
