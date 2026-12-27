# Concord — Milestone M9: Admin dashboard

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M8.5 yet, paste
> those first.

---

You are my engineering tutor. Below is a description of milestone **M9** of my project **Concord**, which is already
built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after each
section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice, make
me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where Kafka
consumer groups, Spring Security, Spring Boot or React specifics matter, tell me to check the official docs rather
than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory, Payment and Notification talk through Kafka in a
choreography saga; every order ends `CONFIRMED` or `CANCELLED`. Every service writes its events through a
**transactional outbox** and deduplicates what it reads with an **inbox** (`processed_events`). Each service owns its
own MySQL database (no service reads another's). M5 added an e2e `ConsistencyChecker` with consistency rules that runs
after every proof test, by reading all the databases directly (allowed, because it is a test). M7 added Auth (RS256
JWTs with a `role` claim) and a gateway; M8 the React customer screens; M8.5 sign-up wallets and customer cancel.

Until M9 the only way to *see* the saga recover from a crash was to read logs or run the e2e tests. M9 makes it
visible.

## What M9 delivered

1. **A sixth service, `admin-service`** (port 8086, own database `admin_db`). It reads every Kafka topic and every
   dead-letter topic into its own tables, asks each service for a small read-only view of its own data, and serves the
   dashboard's API.
2. **Read-only `/admin/*` views in every service**, each about its own data only.
3. **An admin-only gateway route** `/api/admin/**` (403 for customers) and a seeded demo admin `admin@concord.test`.
4. **A live consistency report:** the same six rules as the e2e checker, run on the live system.
5. **Two screens:** *Operations* (`/admin`, refreshes every 2 s) and an *order trace* (`/admin/orders/:id`).
6. **A "Place N demo orders" button** for the live crash demo. Stopping and starting services stays in the terminal:
   the dashboard never controls processes.

**Done when:** a crash test can be shown live and the orders seen recovering on the dashboard.

## 1. Where the dashboard's data comes from (decision D20)

The roadmap asked for stock, orders by state, dead letters, a consistency report and one order's event trace. Two
designs were considered:

| | A: endpoints per service only | B (chosen): a new admin service |
|---|---|---|
| Orders, stock, payments | each service's `/admin` view | same views |
| One order's event trace | **nowhere**: no service keeps the events it published or read | admin service keeps its own copy of every Kafka record |
| Dead letters | **nowhere**: nothing reads the `.DLT` topics | admin service reads them |
| Consistency math | in the browser | in the admin service, testable in Java |
| Cost | — | one more process to run; its event log lags Kafka by a moment |

How B works:

```
                 every topic + every .DLT (own consumer groups: admin-event-log, admin-dead-letters)
 Kafka ───────────────────────────────────────────────▶ admin-service ── event_log, dead_letters (admin_db)
                                                             │
 order / inventory / payment / notification / auth  ◀── GET /admin/*  (each about its OWN data)
                                                             │
 browser ── /api/admin/** ──▶ gateway (role = ADMIN?) ──────▶ /admin/overview, /consistency, /orders/{id}/trace, /demo/orders
```

- **Own consumer groups:** Kafka gives every group its own copy of every record, so the admin service reading
  `order.events` takes nothing away from Inventory, Payment or Notification.
- **Produces nothing:** it does not use the shared `messaging` module (outbox, retries, dead-lettering). It must never
  publish, and a record it can't parse is stored as "unreadable", not sent to a dead-letter topic.
- **`event_log` key = (topic, partition, offset):** one row per Kafka *record*, not per event. A redelivered event is
  a second row with the same `eventId`, which is how the trace can say "Kafka delivered it 2 times; the inbox skipped
  the copy".
- **No database sharing (D8 still holds):** the admin service never connects to another service's database. Each
  service exposes views of its own tables: Order (`/admin/orders`, `/summary`, `/{id}`), Inventory (`/admin/stock`,
  `/admin/reservations`), Payment (`/admin/payments`, `/admin/wallets`), Notification (`/admin/notifications`), Auth
  (`/admin/users`: ids and roles only, no emails, no password hashes). Every service with an outbox gets
  `/admin/outbox`, every consumer `/admin/processed`, both from the shared module.
- **These views are not routed by the gateway.** They are reachable only inside the network, the same trust boundary
  as the identity headers in M7 (D11). Cost: anything inside the network can read them.

## 2. Who can open it (decision D21)

- Auth seeds `admin@concord.test` with `role = ADMIN` (same demo password as the customers).
- The gateway turns the token's `role` claim into a Spring Security authority `ROLE_ADMIN` and allows
  `/api/admin/**` only with it: no token → 401, a customer token → 403, and the request never reaches the admin
  service. It then strips `/api` and forwards to port 8086 like every other route.
- The frontend reads the role from the token only to choose which screens to show (an admin lands on `/admin`, a
  customer is sent away from it). The token is not verified in the browser; editing it there shows an empty dashboard,
  because the gateway still answers 403.
- Cost: roles are fixed at sign-up; there is no screen to grant one.

## 3. The live consistency report (decisions D22, D23)

The six rules (design §7), now checked on the running system from the services' views:

1. Every order ends `CONFIRMED` or `CANCELLED` (PENDING allowed up to the order timeout).
2. Stock: per product, received − available = units in RESERVED + COMMITTED reservations; each settled order's
   reservation matches its status and its lines.
3. Money: CHARGED payments = CONFIRMED totals; a cancelled order never stays charged; per wallet, opening balance −
   balance = its CHARGED payments.
4. Events: every outbox row is in Kafka, every Kafka event has an outbox row, every consumer handled every event meant
   for it, each saga step emitted exactly one event per order, and no dead letters.
5. One notification per final order, for its customer.
6. Every customer account has a wallet.

Three problems a live check has that the e2e checker doesn't:

- **The system never stands still.** An order that settled 2 s ago may not have its notification yet. So anything that
  changed in the last `settle-grace` (10 s) is counted as *in flight* and judged on the next run. Cost: a real problem
  appears up to 10 s late.
- **No global snapshot.** Each service answers at a slightly different moment. The grace window is what makes that
  safe for settled data. The event log is read last, so it is at least as new as the outboxes.
- **A service may be down.** Its rules become **UNKNOWN** ("cannot check: payment is unavailable"), and the verdict is
  "Cannot tell", never "Consistent". A crash must not look like a clean bill of health, nor like data corruption.

**D23:** to prove rules 2 and 3 from each service's *own* data, two columns were added by migration:
`products.stock_received` and `customer_balances.opening_balance`. The migrations fill them from existing rows
(available + held; balance + charged). Cost: a future restock or top-up feature must update them too.

## 4. The screens

**Operations (`/admin`)**, polled every 2 s (the report every 10 s):

- *Services:* health of all seven (gateway, auth, order, inventory, payment, notification, admin) with latency; a
  down one is struck and tinted red, with the reason ("service unreachable").
- *Orders:* pending / confirmed / cancelled, cancel reasons, and **stuck orders** (PENDING longer than 10 s) in a red
  frame with their age; *Latest orders* link to each order's trace.
- *Side column:* stock (free, held, reconciles), reservation and payment counts, dead letters (with the consumer that
  gave up and the exception), event-log counts (records read vs distinct events = redeliveries).
- *Consistency:* the verdict and each rule with its violations.
- *Demo traffic:* places 5, 10 or 20 orders for random demo customers (alice, bob, broke) through Order's API, so some
  are meant to be cancelled.

**Order trace (`/admin/orders/:id`)**, polled every 2 s: each event with its time offset from the first, the service
that published it and the topic, then each consumer that should handle it: *handled +0.68 s*, *not handled yet*, or
*can't tell* (that service is down). Redelivered copies and the order's dead letters are shown; each payload can be
expanded.

How failure is drawn: every part of the page is a `Section {data, error}`. One service down blanks only its own part
("Payment did not answer (service unreachable). The rest of the page still works."). A failed refresh keeps the last
answer on screen and says in red "Not updated since 19:53:33", because a page that goes blank during a crash demo
shows nothing.

Why polling again (D16), not Server-Sent Events: nothing new on the backend, and it survives a gateway or
admin-service restart. Cost: up to 2 s of delay and constant requests; one admin tab costs ~0.6 requests/s, far under
the gateway's rate limit.

## 5. Components

| Piece | What it does |
|---|---|
| `admin-service/eventlog/EventLogListener` | two `@KafkaListener`s: topics → `event_log` (`INSERT IGNORE` on topic/partition/offset), `.DLT` topics → `dead_letters` with the `kafka_dlt-*` headers |
| `admin-service/client/ServiceClient` | calls each service's `/admin/*` view; 1 s connect / 8 s read timeouts |
| `admin-service/health/HealthService` | all `/actuator/health` checks in parallel, 1.5 s each |
| `admin-service/overview/OverviewService` | builds the dashboard in parallel (virtual threads), one `Section` per part |
| `admin-service/consistency/ConsistencyService` | the six rules, grace window, UNKNOWN on missing data |
| `admin-service/trace/TraceService` + `Topology` | one order's events + who should handle each type, read from the inboxes |
| `admin-service/demo/DemoLoadService` | places N orders with correlation ids `demo-<batch>-<n>` |
| gateway `SecurityConfig` | `/api/admin/**` → `hasRole("ADMIN")`, role from the `role` claim |
| `messaging` `OutboxAdminController`, `InboxAdminController` | `/admin/outbox`, `/admin/processed` in every service that has them |
| frontend `usePoll` | polls while the tab is visible, keeps the last good answer, waits `Retry-After` on 429 |
| frontend `AdminDashboardPage`, `AdminTracePage`, `AdminShell` | the two screens, same design system as the shop |

## 6. Tests (results from real runs)

All numbers below are copied from real runs on 27 Dec 2026.

**Admin service (`AdminServiceTest`, 7 tests, real MySQL + Kafka in Testcontainers, the other services faked by a
small HTTP server).** Each test starts from a consistent mini system (one confirmed order, one cancelled out of stock,
with every outbox row, Kafka record and inbox row the real saga would produce) and breaks one thing:

- consistent system → all six rules OK, 7 Kafka records;
- a confirmed order whose payment is REFUNDED → rule 3 violated (and only rule 3), naming the order and
  "CHARGED payments sum to 0 but CONFIRMED totals to 998.00";
- an event Inventory never handled, and a missing notification → found by rules 4 and 5;
- Payment answering 503 → rules 3, 4 and 6 **UNKNOWN**, rules 1, 2 and 5 still OK, verdict not consistent;
- the same event sent twice → the trace shows it once with 2 copies in Kafka, and who handled each event;
- a record on a `.DLT` topic → stored with its consumer group and exception, counted on the overview, and reported
  by rule 4;
- Inventory down → the overview still answers, with Inventory marked down and the stock section saying "HTTP 503".

**Existing services, new admin views:** checks added to existing tests (Inventory: stock reconciles and the inbox
counts the skipped redelivery; Payment: wallet opened with 500, charged 120, reconciles; Order: one order, list by
status, summary, 404; Notification; Auth: the demo admin's token carries `role = ADMIN`, and the user list contains
no emails and no password hashes). Gateway: no token → 401, customer → 403 and the admin service receives nothing,
admin → 200 with identity headers. Full `./mvnw clean install`: order 34, inventory 14, payment 16, notification 8,
auth 12, admin 7, gateway 10 tests, all passing, which also proves the two new migrations run on the existing schemas.

**Frontend (Vitest, 42 tests, 9 new):** the demo admin logs in and lands on Operations without the shop's wallet; a
customer opening `/admin` is sent to the catalogue; services in pipeline order; a Payment crash shows "1 down", the
stuck orders framed with their age, the Payments section "unavailable", and the verdict "Cannot tell"; a broken rule
lists its violation; the demo button posts the chosen count; the trace shows offsets, handlers, "not handled yet" and
redelivered copies; an unknown order id says so. `tsc` build and lint pass (lint: the same 4 warnings as before M9).

**End to end (`AdminIT`, new, every request through the gateway with real tokens; the M5 checker, which reads the
databases, runs after each test and must agree with the dashboard's own report):**

- customer → 403 on the overview and on demo orders; admin → all 7 services up;
- 20 demo orders placed in 1,460 ms; all settled; the trace of one has 4 events, each handled by every consumer;
  both checkers consistent (20 orders, 91 Kafka records);
- **the crash demo:** Payment killed → the dashboard shows it down; 10 demo orders → 10 of 10 stuck; the report says
  rule 3 UNKNOWN, not consistent; Payment restarted → **no order pending or stuck 1,143 ms after Payment was healthy
  again**, none cancelled by the timeout; both checkers consistent (30 orders, 138 Kafka records).

The first run of `AdminIT` failed, and the failure was in the test, not the product: it expected all 10 demo orders to
get stuck, but 3 had been cancelled out of stock by Inventory (they never reach Payment), and the e2e stack's 15 s
order timeout cancelled the other 7 before Payment was back. The test now gives its stack a 90 s timeout, waits until
every pending order is stuck, and checks that none ended by timeout.

**By hand, in the browser, against the real local stack:** stopped Payment, placed 10 demo orders: Payment shown down
("service unreachable"), the orders turned stuck after 10 s, a stuck order's trace showed Payment as "can't tell".
Started Payment again (command at 19:53:51): by the 19:54:06 refresh nothing was pending (6 confirmed, 4 cancelled
because bob's wallet ran out), and the same trace showed the ~35 s gap, then Payment, Order, Inventory and
Notification handling every event. Phone width (375 px) checked: tables reflow, stock keeps its headings.

**Whole e2e module after the fix (`./mvnw -pl e2e-tests verify`):** 25 tests, all passing: AdminIT 3, GatewayIT 8,
ProofIT 7, SagaEndToEndIT 7. In that run the crash demo had 9 of 10 orders stuck (the tenth was out of stock) and
recovered 1,156 ms after Payment was healthy; 20 demo orders took 1,375 ms to place. The module builds came from the
full `clean install` above, whose only failure was that first AdminIT run. "Recovered N ms after the restart" is
measured from the moment the restarted Payment answered its health check, not from the restart command (a JVM start
takes several seconds more).

## 7. Trade-offs to discuss

- **A sixth service vs endpoints only:** the trace and dead letters need someone who reads Kafka; the cost is one more
  process, database and consumer group to run.
- **Views of own data vs reading the databases:** keeps database-per-service, but adds an endpoint per service and
  means the report is only as consistent as the moment each service answers.
- **Grace window:** no false alarms for in-flight orders, but a real problem is seen up to 10 s late.
- **UNKNOWN instead of guessing:** honest during a crash, but the verdict "Cannot tell" needs explaining to a viewer.
- **Polling:** simple and restart-proof; costs delay and constant requests.
- **Admin views unrouted but unauthenticated inside the network:** fine for this project's trust boundary; in
  production they'd need service-to-service authentication or a network policy.

## 8. What does not work yet

- The admin views inside the network have no authentication of their own (same trust boundary as D11).
- No pagination: the report loads up to 20,000 rows per export, then skips the checks that need everything (it says
  so in its warnings).
- The event log keeps every record forever; nothing trims it.
- No admin actions beyond demo orders: no restock, no wallet top-up, no replay of a dead letter.
- On this machine the long-lived dev data reports "Inconsistent": the inventory database was wiped once without
  resetting Kafka, and one account was created before sign-up wallets existed. The report found exactly these; a fresh
  `docker compose` volume starts consistent.
- The duplicate `X-Correlation-Id` header (gateway and Order both add one) is still not fixed.

## Topics to teach me from this milestone

- Kafka consumer groups: why a second group sees every record without affecting the first.
- Dead-letter topics in Spring Kafka and the `kafka_dlt-*` headers.
- Spring Security on WebFlux: mapping a JWT claim to authorities; 401 vs 403.
- Consistency checks on a live system without a global snapshot; grace windows.
- Designing for partial failure in a UI (sections with their own error, stale data kept on screen).
- Polling vs SSE vs WebSockets for a live dashboard.
