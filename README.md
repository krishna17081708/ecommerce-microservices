# Concord

An event-driven order system built to prove one guarantee under failure: **every order ends `CONFIRMED` or
`CANCELLED`, stock is never oversold, and money taken always equals confirmed totals**, even when a service is killed
mid-flight or Kafka delivers an event twice.

Six Spring Boot services talk through Kafka in a **choreography saga** (Order → Inventory → Payment → Notification).
Each one owns its MySQL database, publishes through a **transactional outbox** and deduplicates what it reads with an
**idempotent inbox**. An API gateway checks RS256 JWTs; a React frontend has customer screens and an operations
dashboard that shows a crash and the recovery live. Proof tests kill real service processes and then reconcile every
database against every Kafka record.

Java 21 · Spring Boot 4.2 · Spring Cloud Gateway · Apache Kafka 4.4 (KRaft) · MySQL 8.4 · Flyway · Testcontainers ·
React 19 + TypeScript + Vite · Docker Compose

> A student project (portfolio for backend roles). Payments and e-mails are simulated; there is no real money or mail.

## Contents

- [Architecture](#architecture)
- [Decisions and what they cost](#decisions-and-what-they-cost)
- [Run it](#run-it)
- [Tests](#tests)
- [Test results (from real runs)](#test-results-from-real-runs)
- [What does not work yet](#what-does-not-work-yet)
- [Documentation](#documentation)

## Architecture

```mermaid
flowchart LR
    browser["React frontend<br/>:5173"] -->|"/api/** + JWT"| gw["API gateway :8080<br/>JWT check · roles · CORS<br/>rate limit · correlation id"]

    gw --> auth["Auth :8085"]
    gw --> order["Order :8081"]
    gw --> inv["Inventory :8082"]
    gw --> pay["Payment :8083"]
    gw --> notif["Notification :8084"]
    gw -->|"ADMIN only"| admin["Admin :8086"]

    subgraph kafka ["Kafka (KRaft) · 3 partitions per topic · key = order id"]
        direction TB
        oe[["order.events"]]
        ie[["inventory.events"]]
        pe[["payment.events"]]
        ae[["auth.events<br/>(key = user id)"]]
        dlt[["*.DLT<br/>one per topic"]]
    end

    auth -- UserRegistered --> ae
    order -- "OrderCreated / Confirmed / Cancelled" --> oe
    inv -- "StockReserved / Rejected / Released" --> ie
    pay -- "PaymentSucceeded / Failed / Refunded" --> pe

    oe --> inv & pay & notif
    ie --> order & pay
    pe --> order
    ae --> pay
    oe & ie & pe & ae & dlt -.->|"own consumer groups,<br/>read-only copy"| admin
    admin -.->|"GET /admin/* views<br/>(own data only)"| order & inv & pay & notif & auth

    subgraph mysql ["MySQL 8.4 · one server, one database + one user per service"]
        direction TB
        db1[("auth_db")]
        db2[("order_db")]
        db3[("inventory_db")]
        db4[("payment_db")]
        db5[("notification_db")]
        db6[("admin_db")]
    end
    auth --- db1
    order --- db2
    inv --- db3
    pay --- db4
    notif --- db5
    admin --- db6
```

**One order, happy path:** Order saves `PENDING` and an `OrderCreated` outbox row in one transaction → Inventory
reserves stock with one conditional `UPDATE` → `StockReserved` → Payment charges the simulated wallet →
`PaymentSucceeded` → Order `CONFIRMED` → `OrderConfirmed` → Inventory commits the reservation, Notification stores
one "e-mail". Every failure path ends in a single compensation trigger, `OrderCancelled` (out of stock, payment failed,
timeout, or cancelled by the customer): Inventory releases, Payment refunds if it charged.

| Topic | Producer | Consumers |
|---|---|---|
| `order.events` | Order | Inventory, Payment, Notification |
| `inventory.events` | Inventory | Order, Payment |
| `payment.events` | Payment | Order |
| `auth.events` | Auth | Payment (opens a new user's ₹5,000 demo wallet) |
| `<topic>.DLT` | the consumer that gave up | Admin (shown on the dashboard) |

The admin service reads every topic with its own consumer groups and publishes nothing, so it never changes the saga.
Full flows, races, state machines, event catalogue and tables: [docs/design.md](docs/design.md).

## Decisions and what they cost

Each decision is in [docs/design.md §1](docs/design.md#1-decisions-and-their-costs) with its reasons. The short
version:

| # | Decision | Cost accepted |
|---|---|---|
| D1 | **Choreography saga**, no central orchestrator | the flow is spread over four services; mitigated by correlation ids and the admin trace |
| D2 | **Atomic conditional `UPDATE … WHERE available >= ?`** against overselling | only checks that fit one SQL statement; multi-item orders need all-or-nothing handling |
| D3 | **Timeout cancel + compensation**; a late payment is refunded | extra paths to build and test; a too-short timeout cancels orders that would have succeeded |
| D4 | **Polling outbox publisher** (`FOR UPDATE SKIP LOCKED`), not Debezium | up to one poll interval of delay and constant small DB load |
| D5 | **One topic per producing service**, key = order id | consumers receive event types they don't need and skip them |
| D6 | **`OrderCancelled` is the only compensation trigger** | the order shows CANCELLED a moment before stock is back |
| D7 | Price **snapshot** from Inventory at order time | placing an order fails (503) while Inventory is down |
| D8 | **One MySQL server, one database + user per service** | shared failure and load; production would use separate servers |
| D9 | `X-Customer-Id` header before auth existed | not secure alone; since D11 only the gateway sets it |
| D10 | **RS256 JWT** (15 min), gateway verifies via JWKS | no revocation before expiry; a signing key to manage |
| D11 | Gateway strips and re-sets identity headers; services trust them | only safe if services are reachable solely through the gateway |
| D12 | Public: sign-up, log-in, product reads | the catalogue can be scraped (rate limit only) |
| D13 | In-memory token-bucket rate limit (40 burst / 20 per s) | per gateway instance, reset on restart |
| D14 | Only customer endpoints routed | admin needed its own route later (D21) |
| D15 | JWT in `sessionStorage` | readable by XSS; an `httpOnly` cookie would need CSRF protection |
| D16 | **Polling** for order status and the dashboard, not SSE | wasted requests and up to one interval of delay |
| D17 | Saga steps on the order page derived from the final status | can't show *when* Inventory or Payment acted |
| D18 | Sign-up publishes `UserRegistered`; Payment opens the wallet idempotently | ~1 s after sign-up with no wallet yet |
| D19 | Customer cancel reuses `OrderCancelled`; `@Version` settles the race with payment | the customer can't see whether stock or money was held, only that both are undone |
| D20 | A sixth **admin service** with its own copy of every Kafka record; each service exposes read-only views of its own data | one more process; the services' admin views are reachable inside the network |
| D21 | `/api/admin/**` for `role = ADMIN` only (403 otherwise) | roles fixed at sign-up |
| D22 | **Live consistency report** with a 10 s grace window; a down service makes its rules UNKNOWN, never OK | a real problem shows up to 10 s late |
| D23 | `stock_received` and `opening_balance` columns so each service proves its own rules | two more columns to keep right |

Delivery is **at-least-once** end to end; idempotent consumers make the effect "exactly once".

## Run it

### Prerequisites

| Tool | Version used | Notes |
|---|---|---|
| Docker + Docker Compose | Docker Desktop, engine 29.6 | MySQL, Kafka, Kafka UI; the tests also start their own containers (Testcontainers) |
| JDK | 21 or newer (developed on 23.0.1) | Maven comes with the repo (`./mvnw`) |
| Node.js + npm | developed on 24.15 | only for the frontend |
| bash | Git Bash on Windows | for `scripts/concord.sh` |

Memory: the full stack is MySQL, Kafka and seven JVMs. The end-to-end tests start all of that too.

### 1. Infrastructure

```sh
git clone https://github.com/krishna17081708/ecommerce-microservices.git concord
cd concord
cp .env.example .env          # local-only passwords; .env is git-ignored
docker compose up -d          # MySQL, Kafka (KRaft), topic creation, Kafka UI
docker compose ps             # mysql and kafka "healthy"; kafka-init "exited (0)"
```

On the first start with an empty volume, `infra/mysql/init` creates the six databases (`auth_db`, `order_db`,
`inventory_db`, `payment_db`, `notification_db`, `admin_db`), each with its own user that can touch only that
database, and `infra/kafka/create-topics.sh` creates the four topics and their four `.DLT` twins.

| Component | Port |
|---|---|
| Gateway (the only one the browser calls) | 8080 |
| Order / Inventory / Payment | 8081 / 8082 / 8083 |
| Notification / Auth / Admin | 8084 / 8085 / 8086 |
| Frontend (Vite dev server) | 5173 |
| MySQL / Kafka (from your machine) | 3307 / 9094 |
| Kafka UI | http://localhost:8090 |

A port already taken? Set `MYSQL_PORT`, `KAFKA_PORT`, `KAFKA_UI_PORT` or `GATEWAY_PORT` in `.env` (see
`.env.example`); compose and the start script both read them. If you move the gateway, also create
`frontend/.env.local` with `VITE_API_BASE_URL=http://localhost:<port>`.

### 2. Build

```sh
./mvnw clean install -DskipTests     # builds all jars (drop -DskipTests to run every test, see below)
```

### 3. Start the services

```sh
bash scripts/concord.sh start        # all seven, waits until each /actuator/health is UP
bash scripts/concord.sh status
bash scripts/concord.sh stop payment # stop one (used in the crash demo); start payment brings it back
bash scripts/concord.sh stop         # stop all
```

The script reads `SERVICE_DB_PASSWORD` from `.env`, runs each jar with `java -jar`, and writes logs to `logs/`.
Without it, start each jar yourself with `SERVICE_DB_PASSWORD` set in the environment, e.g.
`java -jar order-service/target/order-service-0.1.0-SNAPSHOT.jar`.

Flyway creates each service's tables on first start; Inventory and Payment seed demo products and wallets.

### 4. Frontend

```sh
cd frontend
npm install
npm run dev                          # http://localhost:5173
```

| Demo account (password `concord-demo-123`) | What it shows |
|---|---|
| `alice@concord.test`, `bob@concord.test` | customers with funded wallets |
| `broke@concord.test` | a ₹0 wallet: orders are cancelled with "payment failed" |
| `admin@concord.test` | the **Operations** dashboard at `/admin` and per-order event traces |
| a new sign-up | gets a ₹5,000 demo wallet about a second later |

The demo password is local-only (set by `DEMO_USER_PASSWORD`, default above).

A crash demo, step by step: [docs/demo-script.md](docs/demo-script.md).

## Tests

```sh
./mvnw clean install                 # every module's tests, then the end-to-end suite (needs Docker)
./mvnw -pl order-service -am test    # one service's tests (unit + Testcontainers)
./mvnw -pl e2e-tests verify          # end-to-end only (after a build): real jars + Testcontainers MySQL/Kafka
cd frontend && npm test              # Vitest + Testing Library, no backend needed
```

- **Module tests** run against real MySQL 8.4 and Kafka 4.4 in throwaway containers (Testcontainers), not mocks.
- **End-to-end tests** (`e2e-tests`) start every service as a real `java -jar` process against Testcontainers MySQL
  and Kafka, use only the public HTTP APIs, and **kill processes** (`destroyForcibly`) mid-flight. After every test a
  `ConsistencyChecker` waits until the system settles and then checks the consistency rules across all databases and
  every Kafka record: every order final; stock taken = units in committed reservations; money charged = confirmed
  totals, cancelled orders refunded; every outbox row in Kafka and every event handled once; one notification per
  final order; one wallet per account.
- Neither needs the `docker compose` stack: they don't touch your local data.

## Test results (from real runs)

Every number here is copied from a real test run's output; none are estimates. The milestone explainers in
[docs/milestones](docs/milestones/README.md) record each run in full, including the tests that were broken on purpose
to check that they can fail.

**From a fresh clone (27 Dec 2026, M10 check):** `git clone`, then `./mvnw clean install` on Windows 11 with Docker
Desktop: **BUILD SUCCESS in 11 min 44 s, 126 tests, 0 failures**: Order 34, Inventory 14, Payment 16, Notification 8,
Auth 12, Admin 7, Gateway 10, end-to-end 25 (`AdminIT` 3, `GatewayIT` 8, `ProofIT` 7, `SagaEndToEndIT` 7). Frontend
`npm test`: 42 tests, 0 failures. Selected `[e2e]` lines from that run:

| Test | Result in that run |
|---|---|
| Flash sale (`ProofIT`) | 40 concurrent orders for 5 units → **5 CONFIRMED, 35 CANCELLED/OUT_OF_STOCK**; 125 Kafka records, 125 distinct |
| Outbox crash | 5 `OrderCreated` saved, **0 in Kafka at the crash**; after the restart 5 records for 5 distinct orders, all CONFIRMED |
| Payment killed mid-load | 18 orders PENDING at the kill; 30 accepted, 0 rejected; restart 7.3 s; **18 CONFIRMED, 12 CANCELLED/PAYMENT_FAILED, none left pending** |
| Inventory / Order killed | 8 accepted, 22 refused while down (503 / connection refused, by design); every accepted order ended final |
| Notification killed | 23 orders PENDING at the kill; 30 accepted; 121 orders → **121 notifications** |
| After all crash tests | consistency checker OK: 121 orders, 483 Kafka records = 483 distinct events, 1 redelivery skipped by an inbox |
| Replay (`SagaEndToEndIT`) | all 62 records re-sent **twice**: state of 16 orders and 16 notifications **unchanged**; 166 duplicates skipped by the inboxes |
| Gateway (`GatewayIT`) | 15 requests with no / garbage / tampered token and forged identity headers → **all 401, 0 orders**; 100-request burst → 43 × 200, 57 × 429; Auth down → existing token still 200 |
| Crash demo (`AdminIT`) | Payment down → **10 of 10 demo orders stuck**, report not consistent; Payment back → no order pending **1,171 ms after Payment was healthy**; both checkers consistent (30 orders, 130 Kafka records) |

Earlier runs, each with its own numbers (crash timing differs from run to run, so do the counts):
[M5 proof tests](docs/milestones/M5-proof-tests.md) (incl. a real crash-induced redelivery caught by the inbox),
[M6](docs/milestones/M6-notification-service.md), [M7](docs/milestones/M7-auth-and-gateway.md),
[M9](docs/milestones/M9-admin-dashboard.md).

**The tests were tested:** code was broken on purpose and the tests had to fail, e.g. removing `AND available >= ?`
made the flash-sale test fail; removing the line that gives stock back on cancel passed every "orders ended final"
assertion but the consistency checker failed it with a stock leak (M2, M5 explainers).

**By hand, against `docker compose`** (fresh clone, its own compose project and ports): order confirmed within 2 s
through the gateway, wallet −998.00; `scripts/concord.sh stop payment` → 10 demo orders stuck, report "not consistent"
with 3 rules UNKNOWN; `start payment` → all 10 settled; report consistent again with all six rules OK.

## What does not work yet

- Services listen on their own ports on the host; the gateway's identity headers (D11) are only safe if only the
  gateway is reachable. In a deployment the services would sit on a private network.
- No refresh tokens or server-side log-out; no admin screen to grant roles.
- The services' `/admin/*` views have no authentication of their own (same trust boundary as D11).
- The admin event log keeps every record forever; no pagination beyond 20,000 rows per report.
- Gateway and Order both add an `X-Correlation-Id` response header (the browser keeps the first).
- Everything runs on one machine: one Kafka broker (replication factor 1) and one MySQL server.
- The services themselves are not in `docker-compose.yml`; they run as local JVMs (`scripts/concord.sh`).

## Documentation

- [docs/design.md](docs/design.md): decisions, flows, races, state machines, event catalogue, tables, consistency
  rules, changes per milestone.
- [ROADMAP.md](ROADMAP.md): tech stack and milestones.
- [docs/milestones](docs/milestones/README.md): one explainer per milestone (M0–M10), with its tests and real results.
- [docs/demo-script.md](docs/demo-script.md): the 2–3 minute demo, shot by shot.
- [frontend/README.md](frontend/README.md): the frontend on its own.
