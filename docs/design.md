# Concord design (M0)

Status: decided on 2026-12-27. Changes after this point must update this file. Updated in M3–M7 (see §9–§13).

## 1. Decisions and their costs

| # | Decision | Chosen | Why | Cost we accept |
|---|---|---|---|---|
| D1 | Saga style | **Choreography** | 3 steps only; no central coordinator; fewer message types | the flow is spread across services, so it's harder to see; mitigated by correlation ids and the admin trace view (M9) |
| D2 | Overselling | **Atomic conditional UPDATE** (`… SET available = available - ? WHERE id = ? AND available >= ?`) | one short row lock, no read-then-write gap | only works for checks that fit in one SQL statement; multi-item orders need all-or-nothing handling (see §6) |
| D3 | Stuck orders | **Timeout cancel + compensation**; a late payment is refunded | keeps the guarantee "every order ends CONFIRMED or CANCELLED" without humans | extra paths (refund, cancellation markers) to build and test; a timeout set too short cancels orders that would have succeeded |
| D4 | Outbox publishing | **Polling publisher** (`SELECT … FOR UPDATE SKIP LOCKED`) | no extra infrastructure; easy to test | publishing delay up to one poll interval; constant small DB load; Debezium (binlog CDC) would avoid both but adds a connector to run |
| D5 | Topic layout | **One topic per producing service**, key = order id | all events of one service for one order stay in order; few topics | consumers receive event types they don't need and must skip them |
| D6 | Compensation trigger | **`OrderCancelled` is the single trigger** for releasing stock and refunding | one path for every cancel reason (rejected stock, failed payment, timeout) | the order shows CANCELLED a moment before stock is actually back |
| D7 | Product price at order time | Order calls Inventory's catalogue API **once at creation** and stores a **snapshot** (name, price) in the order lines | the client is never trusted with prices; old orders keep the price paid | creating an order fails (HTTP 503) while Inventory is down |
| D8 | Infrastructure | **One MySQL server, one database + one user per service** | saves memory on an 8 GB Docker; MySQL permissions still enforce "no reading other services' data" | the services share one server's failure and load; in production they would be separate servers |
| D9 | Customer identity before M7 | `X-Customer-Id` header | lets M1–M6 run without auth | not secure on its own; since M7 the gateway sets it from a verified token (D11) |
| D10 | Tokens (M7) | **RS256 JWT**, 15 min, signed by Auth; the gateway verifies with Auth's public key (JWKS) | the gateway can check tokens but never mint one; no call to Auth per request | no revocation before expiry; a key to manage (without a configured key, Auth generates one per start, so tokens die on restart) |
| D11 | Trust boundary (M7) | gateway **removes** client `X-Customer-Id`/`X-User-Role`, sets them from the token; services trust the header | services stay simple (no JWT code in each) | only safe if services are reachable solely through the gateway (network isolation) |
| D12 | Public routes (M7) | sign-up, log-in, `GET /api/products/**`; everything else needs a token | catalogue browsable before log-in | the catalogue can be scraped (rate limit only) |
| D13 | Rate limit (M7) | in-memory token bucket per user (per IP without a token), 40 burst / 20 per s | no Redis to run | counts per gateway instance, reset on restart |
| D14 | Exposure (M7) | only customer endpoints routed: orders, products, `/api/wallet`, notifications, auth | internal views (`/payments`, `/reservations`, `/balances/{id}`) can't be reached from outside | an admin needs its own route later (M9) |
| D15 | Browser session (M8) | JWT in `sessionStorage`, decoded (not verified) for `sub`/`exp`; sign-out at `exp` or on 401 | no backend change; no CSRF exposure (header, not cookie) | readable by any script on the page (XSS); an `httpOnly` cookie would need gateway changes + CSRF protection |
| D16 | Order status updates (M8) | **polling** with backoff (0.5 s → 1 s → 2 s), `Retry-After` on 429 | no push endpoint needed; sagas settle in ~1–2 s | wasted requests, up to one interval of delay, load grows with watchers; SSE would need a Kafka-to-HTTP endpoint |
| D18 | New-account wallet (M8.5) | Auth publishes **`UserRegistered`** (outbox, same transaction as the user row) on a new topic `auth.events`; Payment opens the wallet with a configurable welcome balance (₹5,000), guarded by its inbox **and** `INSERT IGNORE` on the primary key | sign-up can't succeed without its event; a duplicate or replay never tops a wallet up; Auth needs no call to Payment | eventual consistency: for ~1 s after sign-up the wallet doesn't exist yet (the UI shows "Opening wallet…" and waits); Auth now depends on Kafka to *publish* (not to sign up: the outbox holds the event) |
| D19 | Customer cancel (M8.5) | `POST /orders/{id}/cancel` while PENDING reuses **`OrderCancelled`** (reason `CANCELLED_BY_CUSTOMER`) as the single compensation trigger (D6); `@Version` decides the race with `PaymentSucceeded` | no new event type, no new code in Inventory or Payment; repeat clicks are idempotent | after the click the customer can't see *whether* stock was held or money taken, only that both are undone; PENDING lasts ~1 s, so it is mostly useful when a service is slow or down |
| D20 | Admin data (M9) | a sixth service, **admin-service**: its own consumer groups read every topic (and every `.DLT`) into its own `event_log`/`dead_letters` tables; everything else comes from small read-only `/admin/*` views each service exposes about its **own** data | no service reads another's database (D8 holds); the per-order trace and dead letters exist nowhere else; the report runs on the live system | one more process to run; its event log lags Kafka by a moment; the services' admin views are reachable by anything inside the network (same trust boundary as D11) |
| D21 | Admin access (M9) | gateway route `/api/admin/**` → admin-service, allowed only for tokens with `role = ADMIN` (403 otherwise); a seeded demo admin `admin@concord.test` | the role check sits in one place, next to the token check; customers can't reach any internal view | role is fixed at sign-up (no admin UI to grant it); the frontend hides admin screens by the token's role claim, which is display only |
| D22 | Live consistency report (M9) | the six rules (§7) checked from the services' admin views; anything that changed within the last **10 s** (`settle-grace`) is "in flight" and not judged; a service that doesn't answer makes its rules **UNKNOWN**, never OK | a crash shows as "cannot tell", not as a false "consistent" or false "broken"; no global snapshot needed | a real problem shows up to 10 s late; each service's answer is a snapshot from a slightly different moment |
| D23 | Self-checking data (M9) | `products.stock_received` and `customer_balances.opening_balance` (migrations fill them from existing rows) | Inventory and Payment can prove rules 2 and 3 on their own data (received − available = held; opening − balance = charged) | two more columns to keep right; a future restock or top-up must update them too |
| D17 | Saga view (M8) | steps **derived from the final status** + reason; notification step only when found | never shows something the API can't prove | can't show when Inventory/Payment acted; a per-order event history endpoint would |

Delivery guarantee: **at-least-once** end to end. The outbox may publish an event twice (crash after sending, before marking it sent), and Kafka may redeliver. Every consumer is idempotent (processed-events table), which turns at-least-once into "effectively once".

## 2. Services, topics and who listens to what

```
                  order.events                inventory.events             payment.events
Order        produces  OrderCreated        consumes StockRejected       consumes PaymentSucceeded
                       OrderConfirmed                                           PaymentFailed
                       OrderCancelled
Inventory    consumes  OrderCreated        produces StockReserved
                       OrderConfirmed               StockRejected
                       OrderCancelled               StockReleased
Payment      consumes  OrderCancelled      consumes StockReserved       produces PaymentSucceeded
                                                                                 PaymentFailed
                                                                                 PaymentRefunded
Notification consumes  OrderConfirmed
                       OrderCancelled

                  auth.events (M8.5, key = user id)
Auth         produces  UserRegistered
Payment      consumes  UserRegistered   → opens the new user's wallet
```

Since M9 the **admin service** reads every topic above and every `.DLT` with its own consumer groups
(`admin-event-log`, `admin-dead-letters`), only to keep its own copy; it produces nothing, so it never changes the
saga.

Topics: `order.events`, `inventory.events`, `payment.events`, and since M8.5 `auth.events`; 3 partitions each; created by `infra/kafka/create-topics.sh`, together with their dead-letter topics `<topic>.DLT` (3 partitions each, since M4).

## 3. Flows

Happy path:
```
Client ─POST /orders─► Order: PENDING ─OrderCreated─► Inventory: reserve ─StockReserved─► Payment: charge
                                                                                              │
Notification ◄─OrderConfirmed─ Order: CONFIRMED ◄──────────────PaymentSucceeded───────────────┘
Inventory   ◄─OrderConfirmed─  (reservation becomes COMMITTED)
```

Not enough stock:
```
Order: PENDING ─OrderCreated─► Inventory: StockRejected ─► Order: CANCELLED ─OrderCancelled─► Notification
                                                                             (Inventory, Payment: nothing to undo)
```

Payment failed:
```
… StockReserved ─► Payment: PaymentFailed ─► Order: CANCELLED ─OrderCancelled─► Inventory: release ─StockReleased
```

Timeout (an order stays PENDING longer than `order.pending-timeout`, default 2 minutes):
```
Order checker: CANCELLED (reason TIMEOUT) ─OrderCancelled─► Inventory: release if reserved
                                                          ─► Payment:   refund if charged ─PaymentRefunded
```

### The races that matter (and the rule that handles each)

| Race | Rule |
|---|---|
| Timeout and `PaymentSucceeded` reach Order at the same time | optimistic locking: `orders.version` (`@Version`) makes the second commit fail instead of overwriting the first. The loser reloads, sees a final state, and is ignored and logged. (Chosen over a conditional UPDATE in M1 because the state machine lives in the entity; cost: the loser needs a retry path.) |
| Payment charges, then `OrderCancelled` arrives | Payment refunds and publishes `PaymentRefunded`. |
| `OrderCancelled` reaches Payment **before** `StockReserved` (different topics, so no ordering between them) | Payment stores a **cancellation marker** (`payments` row with status `CANCELLED_BEFORE_CHARGE`); a later `StockReserved` for that order is skipped, never charged. |
| `OrderCancelled` reaches Inventory **before** `OrderCreated` | same idea: a `reservations` row with status `CANCELLED`; a later `OrderCreated` is skipped, nothing reserved. |
| The same event arrives twice | processed-events table: check, apply and record in one local transaction. |

## 4. Order state machine

```
            StockRejected / PaymentFailed / timeout
   PENDING ───────────────────────────────────────► CANCELLED   (final)
      │
      └──── PaymentSucceeded ─────────────────────► CONFIRMED   (final)
```

Allowed: `PENDING → CONFIRMED`, `PENDING → CANCELLED`. Everything else is rejected (for example `CONFIRMED → PENDING`, `CANCELLED → CONFIRMED`). A late `PaymentSucceeded` on a `CANCELLED` order changes nothing in Order; Payment's refund handles the money.

Inventory reservation states: `RESERVED → COMMITTED` (order confirmed), `RESERVED → RELEASED` (order cancelled), plus `REJECTED` and `CANCELLED` (cancellation marker).
Payment states: `CHARGED → REFUNDED`, `FAILED`, `CANCELLED_BEFORE_CHARGE`.

## 5. Event catalogue

Every saga event is a JSON message with this envelope; the Kafka message key is `orderId`. Account events (M8.5,
`auth.events`) use the same envelope with `userId` in place of `orderId`, and the user id as the key.

| Field | Meaning |
|---|---|
| `eventId` | UUID, unique per event; used for idempotency |
| `eventType` | e.g. `OrderCreated` |
| `eventVersion` | starts at 1; bumped when the payload changes incompatibly |
| `orderId` | the saga id and Kafka key |
| `correlationId` | traces one request across services and logs |
| `occurredAt` | UTC timestamp |
| `payload` | event-specific fields below |

| Event | Producer | Payload |
|---|---|---|
| `OrderCreated` | Order | customerId, items[productId, quantity, unitPrice], totalAmount, currency |
| `OrderConfirmed` | Order | customerId, totalAmount |
| `OrderCancelled` | Order | customerId, reason (`OUT_OF_STOCK`, `PAYMENT_FAILED`, `TIMEOUT`, `CANCELLED_BY_CUSTOMER` since M8.5) |
| `StockReserved` | Inventory | customerId, totalAmount, currency |
| `StockRejected` | Inventory | reason, items that were short |
| `StockReleased` | Inventory | items[productId, quantity] released |
| `PaymentSucceeded` | Payment | paymentId, amount |
| `PaymentFailed` | Payment | reason (`INSUFFICIENT_FUNDS`, `UNKNOWN_CUSTOMER`) |
| `PaymentRefunded` | Payment | paymentId, amount |
| `UserRegistered` (M8.5) | Auth | userId (no e-mail: Payment doesn't need it) |

`StockReserved` carries the amount so Payment needs nothing from Order's database.

Versioning rule: adding an optional field is compatible (consumers ignore unknown fields). Removing or renaming a field needs a new `eventVersion`, and consumers must handle both versions until the old one is gone.

## 6. Tables per service

Every service that publishes has `outbox`; every service that consumes has `processed_events`. The code that uses
them lives once, in the shared `messaging` module (since M2); the tables stay in each service's own database.

```sql
-- shared shape (in each service's own database)
outbox(id BIGINT AUTO_INCREMENT PK, event_id CHAR(36) UNIQUE, topic VARCHAR(100), message_key VARCHAR(64),
       event_type VARCHAR(50), payload MEDIUMTEXT, created_at DATETIME(6), published_at DATETIME(6) NULL,
       INDEX (published_at, id))
-- payload is text on purpose: MySQL's JSON type re-parses the document and stored 3998.00 as 3998.0 (found in M2)
processed_events(event_id CHAR(36) PK, event_type VARCHAR(50), processed_at DATETIME(6),
                 duplicate_count INT NOT NULL DEFAULT 0)
-- duplicate check: INSERT … ON DUPLICATE KEY UPDATE duplicate_count = duplicate_count + 1 → 1 row = new, 2 = duplicate
-- (a no-op update is reported as 1 row by MySQL Connector/J's defaults, so it can't tell duplicates apart; found in M3)
```

order_db
```sql
orders(id CHAR(36) PK, customer_id VARCHAR(64), status VARCHAR(20), total_amount DECIMAL(12,2), currency CHAR(3),
       cancel_reason VARCHAR(30) NULL, correlation_id VARCHAR(64) NULL, created_at, updated_at, version,
       INDEX (status, created_at))
order_items(order_id FK, product_id VARCHAR(64), product_name VARCHAR(200), unit_price DECIMAL(12,2), quantity INT)
```

inventory_db
```sql
products(id VARCHAR(64) PK, name VARCHAR(200), price DECIMAL(12,2), currency CHAR(3),
         available INT NOT NULL CHECK (available >= 0), updated_at)
reservations(order_id CHAR(36) PK, customer_id, status VARCHAR(20), total_amount NULL, currency NULL,
             created_at, updated_at)   -- amount/currency NULL only for a CANCELLED marker
reservation_items(order_id FK, product_id, quantity INT)
```
Multi-item orders: all items are decremented in **one local transaction**, items sorted by product id (fixed lock
order avoids deadlocks, as in the wallet). If any conditional UPDATE changes 0 rows, the whole transaction rolls back
and `StockRejected` is published.

payment_db
```sql
customer_balances(customer_id VARCHAR(64) PK, balance DECIMAL(12,2) NOT NULL CHECK (balance >= 0), currency CHAR(3),
                  updated_at)
payments(order_id CHAR(36) PK, payment_id CHAR(36) UNIQUE, customer_id, amount DECIMAL(12,2) NULL, currency NULL,
         status VARCHAR(30), failure_reason VARCHAR(30) NULL, created_at, updated_at)
-- amount/currency NULL only for a CANCELLED_BEFORE_CHARGE marker (OrderCancelled doesn't carry the amount)
```
Charging uses the same atomic pattern: `UPDATE customer_balances SET balance = balance - ? WHERE customer_id = ? AND balance >= ?`.

notification_db (M6; consumer only, so `processed_events` but no `outbox`)
```sql
notifications(id BIGINT AUTO_INCREMENT PK, event_id CHAR(36) UNIQUE, order_id CHAR(36), customer_id VARCHAR(64),
              type VARCHAR(30) CHECK IN ('ORDER_CONFIRMED','ORDER_CANCELLED'), message TEXT, created_at DATETIME(6),
              UNIQUE (order_id, type), INDEX (customer_id, created_at))
```

auth_db (M7)
```sql
users(id VARCHAR(64) PK, email VARCHAR(254) UNIQUE, password_hash VARCHAR(100), role VARCHAR(20), created_at)
-- id VARCHAR(64), not CHAR(36): it IS the customer id (demo users keep the wallet ids cust-alice …; new users a UUID)
```

## 7. Consistency rules (checked after every proof test in M5)

1. Every order older than the timeout is `CONFIRMED` or `CANCELLED`.
2. For each product: initial stock − available = quantity in `COMMITTED` reservations (+ `RESERVED` ones still in flight).
3. Money: sum of `CHARGED` payments = sum of `CONFIRMED` order totals; every cancelled order that was charged is `REFUNDED`.
4. No `eventId` is processed twice by the same service.
5. (M6) Every final order has exactly one notification, matching its status, for its customer.
6. (M8.5) Every account created by sign-up has exactly one wallet and exactly one `UserRegistered`; every new wallet
   belongs to such an account, and its money is counted from the welcome balance in rule 3.

Built in M5 as `ConsistencyChecker` (e2e tests); the exact checks, including the stricter per-order ones, are in §11.
Since M9 the same rules also run on the live system in the admin service (D22), from each service's API instead of
its database.

## 8. Ports

| Component | Port |
|---|---|
| Gateway (M7) | 8080 |
| Order / Inventory / Payment | 8081 / 8082 / 8083 |
| Notification / Auth (M6, M7) | 8084 / 8085 |
| Admin (M9) | 8086 |
| Kafka UI | 8090 |
| MySQL | 3307 |
| Kafka (from your machine) | 9094 |

## 9. Changes in M3

- **Duplicate detection fixed** (§6): `processed_events.duplicate_count`; the old no-op `ON DUPLICATE KEY UPDATE` could
  not tell a duplicate from a new row under MySQL Connector/J's default `CLIENT_FOUND_ROWS`.
- **Out-of-stock orders leave a Payment marker.** Payment only sees `OrderCancelled` and can't tell "stock rejected"
  from "cancel overtook `StockReserved`", so it stores `CANCELLED_BEFORE_CHARGE` for every cancelled order it never
  charged. Cost: one row per such order, never cleaned up (yet).
- **Payment's cancel path uses `SELECT … FOR UPDATE`** on the `payments` row; a charge racing with it loses on the
  primary key, rolls back fully (debit included) and is retried by the Kafka error handler.
- **Order retries optimistic-lock conflicts in-process** (3 attempts, each a fresh transaction), then falls back to the
  Kafka error handler.
- The Inventory `CANCELLED` marker can't occur in normal running (same topic and key as `OrderCreated`); it protects
  against an `OrderCreated` that is skipped and replayed later (M4 dead-letter replay).
- `KafkaErrorHandlingConfig` moved to the shared `messaging` module; `StockReleased` items are `{productId, quantity}`.
- End-to-end tests (`e2e-tests`, Failsafe, `./mvnw verify`) run the real service jars against Testcontainers.

## 10. Changes in M4

- **Dead-letter topics:** after retries (1 s growing to 30 s, for up to 5 min; `concord.kafka.retry.*`), or at once for
  unreadable/invalid records, a failed record goes to `<topic>.DLT` (same partition, key, value, headers, plus
  `kafka_dlt-*` exception headers). The destination is named in code, not left to Spring Kafka's default (4.x uses
  `-dlt`). A dead record's order stays PENDING and is then cancelled by the timeout.
- **Stuck-order checker (D3 built):** every `check-interval-ms` (10 s) Order cancels up to `batch-size` (100) orders
  PENDING longer than `pending-timeout` (2 min), one transaction each; a version conflict means the order was just
  confirmed, so the checker skips it without retrying.
- **Correlation ids:** Order validates `X-Correlation-Id` (1–64 of `[A-Za-z0-9._-]`, else a new UUID) and stores it on
  the order; every service puts the event's correlation id and order id into the logging MDC (shared Kafka record
  interceptor); log pattern `[corr=… order=…]`.
- **"Replay twice changes nothing"** is checked by an end-to-end test that compares whole-database snapshots. Breaking
  only `processed_events` didn't change state (the business-state checks are a second idempotency layer); breaking both
  did.

## 11. Changes in M5

- **Consistency checker** (`e2e-tests/ConsistencyChecker`): runs after every end-to-end test. It first waits until the
  system is settled (consumer groups caught up, outboxes drained, no `PENDING` order), then reads all three databases
  through the test's root connection plus every Kafka record, and reports every violation. §7 made precise:
  - rule 1: `PENDING` longer than the timeout + 10 s is a violation;
  - rule 2 adds per-order checks: `CONFIRMED` ⇔ reservation `COMMITTED`; a cancelled order's reservation is
    `REJECTED`/`RELEASED`/`CANCELLED`; reserved units = ordered units;
  - rule 3 adds: a confirmed order's payment is `CHARGED` with the order total; per customer, money taken = their
    `CHARGED` payments;
  - rule 4 is checked on **effects**, because the `processed_events` primary key already makes a duplicate row
    impossible: every outbox row reached Kafka, every Kafka event has an outbox row, every handled event is in the
    handler's `processed_events`, each saga step emitted exactly one event per order, and the dead-letter topics are
    empty.
  It lives in the tests because it needs to read every service's database (possible only with D8's single server and
  root access); an admin endpoint per service is planned for M9.
- **Crash tests** kill one service process at a time (`destroyForcibly`) during 30 orders and restart it; the outbox
  crash test runs Order with `concord.outbox.scheduler-enabled=false` to make "saved but not published" certain.
- **Test stack only:** consumers use `session.timeout.ms=6000` / `heartbeat.interval.ms=2000`, so a restarted service
  doesn't wait the default 45 s for Kafka to drop its killed predecessor from the group. The services' own
  `application.yml` keep Kafka's defaults.
- No production code changed in M5.

## 12. Changes in M6

- **Notification service** (port 8084, `notification_db`, consumer group `notification-service`): reads
  `order.events`, acts on `OrderConfirmed` / `OrderCancelled`, skips `OrderCreated` by header. Each final event stores
  one row in `notifications` and logs one "email" line (`EMAIL to customer … [ORDER_CONFIRMED]: …`), in the same
  transaction as the inbox record. `GET /notifications` (header `X-Customer-Id`, D9; `limit` 1–100, default 50)
  lists the caller's notifications, newest first.
- **Three duplicate guards:** the inbox (`processed_events`, same eventId); the business check "this order already
  has a notification of this type" (a *different* event saying the same thing: new eventId, so the inbox can't see
  it); and the unique key `(order_id, type)` as the database backstop.
- **Consumer-only wiring:** Notification scans only `messaging.inbox`, `messaging.kafka` and `messaging.logging`.
  Scanning all of `dev.concord` would start an outbox poller and require an `outbox` table that stays empty forever.
  Failed records still go to `order.events.DLT` (the error handler's producer).
- **Consistency rule 5** (checker, e2e): every final order has exactly one notification, of the kind matching its
  status, sent to the order's customer; none for an order that isn't final. The M4 replay snapshot now includes
  notifications, so "replay twice changes nothing" covers them too.
- Notification is a leaf: if it is down, orders still complete; notifications are sent when it comes back
  (it resumes from its committed offsets).

## 13. Changes in M7

- **Auth service** (8085, `auth_db`): `POST /auth/signup` (email, password 8–72 chars: 72 is all BCrypt reads),
  `POST /auth/login` → `{accessToken, tokenType: Bearer, expiresIn: 900}`, `GET /.well-known/jwks.json` (public key
  only). BCrypt (cost 10) password hashes; email stored lower-case, unique; one error message for "unknown email" and
  "wrong password", and the unknown case still runs a BCrypt check (no timing hint). Claims: `iss`, `sub` (user id =
  customer id), `role`, `iat`, `exp`, `jti`; no email (a JWT is readable by whoever holds it). Demo users
  alice/bob/broke@concord.test get the ids of the demo wallets (seeded in code, `concord.auth.demo-users.*`).
- **Gateway** (8080, Spring Cloud Gateway 5.1 / release train 2026.0.1, reactive): routes `/api/auth/{signup,login}`,
  `/api/orders/**`, `GET /api/products/**`, `GET /api/wallet`, `GET /api/notifications` (prefix `/api` stripped).
  JWT check (RS256 only, signature, expiry with 60 s skew, issuer, subject) → 401; identity headers (D11);
  correlation id at the edge (same rule as Order's filter; also on 401 responses); CORS for `http://localhost:5173`
  (GET/POST, headers Authorization/Content-Type/X-Correlation-Id, no credentials); rate limit (D13) → 429 +
  `Retry-After: 1`. Stateless: no session, no CSRF token (no cookies).
- **Service changes:** Order `GET /orders?limit=` (the caller's own orders, newest first; index `(customer_id,
  created_at)`); Payment `GET /wallet` (the caller's balance). Existing ownership rule kept: someone else's order is 404.
- **Not done yet:** services still listen on their own ports on this machine, so anyone local could call them with a
  forged `X-Customer-Id`; in a deployment only the gateway would be exposed (private network / Docker network).
  New accounts have no wallet yet (orders fail with `UNKNOWN_CUSTOMER`); a `UserRegistered` event opening a wallet
  would fix that. No refresh tokens, no log-out/revocation, no admin role use until M9.

## 14. Changes in M8

- **Frontend** (`frontend/`, React 19 + TypeScript + Vite 8, React Router 8; dev server `http://localhost:5173`, the
  only origin the gateway's CORS allows). Calls only the gateway (`VITE_API_BASE_URL`, default
  `http://localhost:8080`). Screens: log in / sign up, catalogue with live stock, order slip, order status, my orders,
  wallet, notifications. No backend code changed.
- **Session (D15):** the JWT is kept in `sessionStorage` (per tab), decoded but never verified in the browser
  (`sub`, `exp`); the app signs out at `exp` and on any 401 to a request that carried the token. Cost: readable by
  XSS; an `httpOnly` cookie would need gateway changes plus CSRF protection.
- **Order status (D16):** polling `GET /orders/{id}` every 0.5 s (first 10 s), 1 s (to 60 s), then 2 s; `Retry-After`
  honoured on 429; then `GET /notifications` until this order's notification appears (max 15 s). No SSE/WebSocket
  endpoint yet.
- **Proven steps only (D17):** saga steps on the order page are derived from the final status and `cancelReason`
  (e.g. `PAYMENT_FAILED` ⇒ stock reserved then released); the notification step only when it was found. Timings use
  the browser's clock from Place order, never the server's `createdAt`.
- **Errors shown to the customer:** ProblemDetail title/detail; 503 on order create ⇒ "no order was created";
  the correlation id is read but not shown (a customer has no use for it; it stays in the logs and on the order).
- **Product photos:** five bundled stock photos (Pexels license, credits in `frontend/src/assets/products/`),
  matched by product id in the frontend because Inventory has no image field; a product without one gets an
  initial-letter plate.
- **Not done yet:** both the gateway and the Order service add `X-Correlation-Id` to responses, so browsers see a
  duplicated value (the client keeps the first); no refresh tokens or server-side log-out; new accounts still have no
  wallet (fixed in M8.5); no admin screens (M9).

## 15. Changes in M8.5

- **Welcome wallet (D18).** `AccountService.signUp` saves the user and appends `UserRegistered` to Auth's new outbox
  (`V2__outbox.sql`) in one transaction; Auth now runs the shared outbox poller and publishes to `auth.events`.
  Payment also listens to `auth.events`; `WalletService` checks its inbox, then
  `INSERT IGNORE INTO customer_balances` with `concord.payment.welcome-wallet.balance` (₹5,000 INR, simulated). An
  existing wallet is never changed. Demo users publish nothing: their wallets are seeded.
- **Envelope.** `EventEnvelope` requires an `orderId`, so account events use `UserEventEnvelope` (same fields, `userId`
  instead). `OutboxWriter` has an overload for it; the correlation-id interceptor doesn't log a user id as `orderId`.
- **Customer cancel (D19).** `POST /orders/{id}/cancel` (routed by the existing `/api/orders/**` gateway route):
  PENDING → CANCELLED/`CANCELLED_BY_CUSTOMER` + one `OrderCancelled` carrying the order's **original** correlation id;
  already cancelled by the customer → 200, no second event; CONFIRMED or cancelled for another reason → 409 with
  `orderStatus`; unknown or someone else's → 404. Up to 3 attempts on an optimistic-lock conflict.
- **Race with payment.** Cancel wins → the late `PaymentSucceeded` is ignored and Payment refunds it (existing M4
  logic). Payment wins → the cancel retries, reads CONFIRMED, answers 409; no `OrderCancelled` is written.
- **Notification** text for `CANCELLED_BY_CUSTOMER`: "you cancelled it. Any amount charged will be refunded."
- **Frontend.** Two-step "Cancel order" on a pending order (409 shown as "too late, already confirmed"); a 404 wallet
  is read as "Opening wallet…" and retried for 10 s before it counts as "No wallet"; Place order waits meanwhile.
- **Tests.** Auth: event written with the user, none for failed sign-ups or demo users. Payment `WalletTest`: welcome
  balance, duplicates, existing wallet untouched, concurrent copies, through Kafka. Order `OrderCancelTest`: 7 cases
  including both sides of the version race. e2e: rule 6, new account confirmed, cancel with Payment down, 409 after
  confirm. The e2e harness now waits for a killed service's port to be free before restarting it.

## 16. Changes in M9

- **Admin service (D20)** `admin-service`, port 8086, database `admin_db` (`infra/mysql/init` creates it). Tables
  `event_log` (one row per Kafka record, key = topic/partition/offset, so a redelivered event is a second row) and
  `dead_letters` (with the `kafka_dlt-*` headers: original topic, consumer group, exception). It does not use the
  shared `messaging` module: it must never publish, and a record it can't parse is stored as unreadable, not
  dead-lettered.
- **Service admin views**, read-only, not routed by the gateway: Order `/admin/orders[/summary|/{id}]`, Inventory
  `/admin/stock`, `/admin/reservations`, Payment `/admin/payments`, `/admin/wallets`, Notification
  `/admin/notifications`, Auth `/admin/users` (ids and roles only: no emails, no hashes). Every service with an
  outbox has `/admin/outbox`; every consumer has `/admin/processed` (both from `messaging`).
- **Admin API** (`/api/admin/**` through the gateway, ADMIN only, D21): `overview` (health of all services, orders by
  status, stuck orders = PENDING longer than `stuck-after` 10 s, latest orders, stock, reservation and payment counts,
  dead letters, event-log counts), `orders/{id}/trace` (the order's events in order, who produced each, which consumers
  handled it from their inboxes, redelivered copies), `consistency` (D22), `dead-letters`, and `demo/orders`
  (places 1–200 orders for random demo customers through Order's API, for the live demo).
- **Each part of a page is a `Section` {data, error}**: one service down blanks its own part, never the whole page.
- **Migrations:** Inventory `V4__products_stock_received.sql`, Payment `V2__customer_balances_opening_balance.sql`
  (D23). Gateway: `ADMIN_URL`, role from the `role` claim as `ROLE_ADMIN`.
- **Frontend:** an admin lands on `/admin` (Operations), polled every 2 s (consistency every 10 s), and
  `/admin/orders/:id` (trace, every 2 s). A failed poll keeps the last answer on screen, marked stale. Customers are
  sent away from `/admin`, admins away from the shop.
- **Done when:** a crash test can be shown live and the orders seen recovering on the dashboard.


## 17. Changes in M10

- **Host ports configurable** (`docker-compose.yml`): `MYSQL_PORT`, `KAFKA_PORT`, `KAFKA_UI_PORT` from `.env`, with the
  §8 values as defaults; Kafka's `EXTERNAL` advertised listener uses `KAFKA_PORT` too, so clients on the host are sent
  to the port they actually reach. A second copy of the stack also needs its own compose project (`-p <name>`), since
  the file sets `name: concord`.
- **`scripts/concord.sh start|stop|status [service…]`** runs the seven jars on the host: reads `SERVICE_DB_PASSWORD`
  (and the port overrides, plus `GATEWAY_PORT`) from `.env`, sets `DB_PORT`, `KAFKA_BOOTSTRAP` and `GATEWAY_URL` to
  match, logs to `logs/` (git-ignored), waits for `/actuator/health`. No service code changed.
- **Documentation:** root `README.md`, `docs/demo-script.md`, `docs/resume-bullets.md`.
