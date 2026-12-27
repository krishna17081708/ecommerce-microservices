# Concord: tech stack and milestones

Rule for every milestone: **correctness first, UI last**. Gateway, auth and frontend start only after the proof tests
(M5) pass. Versions: use the latest stable release of each tool when you start, and check its official docs.

## Tech stack

### Backend services
| Area | Choice | Used for |
|---|---|---|
| Language | Java 21 | all services |
| Framework | Spring Boot | Order, Inventory, Payment, Notification, Auth |
| Build | Maven (multi-module) | one repo, one module per service plus a shared `events` module |
| Persistence | Spring Data JPA + MySQL 8 (InnoDB) | one database per service |
| Migrations | Flyway | schema per service |
| Validation | Jakarta Bean Validation | request checks |
| API docs | springdoc-openapi (Swagger UI) | each service's REST endpoints |

### Messaging and consistency
| Area | Choice | Used for |
|---|---|---|
| Event broker | Apache Kafka (KRaft mode, no ZooKeeper) | all events between services |
| Kafka client | Spring for Apache Kafka | producers, consumers, retries, dead-letter topics |
| Event format | JSON with an event id, type, version, order id, timestamp, correlation id | event contract |
| Saga | choreography or orchestration (decide in M0) | order flow and compensation |
| Outbox | outbox table + polling publisher (`SELECT … FOR UPDATE SKIP LOCKED`); Debezium CDC only as an optional upgrade | reliable publishing |
| Idempotency | processed-events table with a unique event id | no double charges or reservations |
| Scheduling | Spring `@Scheduled` | outbox publisher, stuck-order checker |

### Edge and security
| Area | Choice | Used for |
|---|---|---|
| API gateway | Spring Cloud Gateway | routing, JWT check, CORS, rate limiting, correlation id |
| Authentication | Spring Security + JWT, BCrypt password hashing | sign up, log in, protected endpoints |

### Frontend
| Area | Choice | Used for |
|---|---|---|
| Framework | React + TypeScript + Vite (confirmed in M8: React 19, React Router 8, Vitest) | customer and admin screens |
| Design | `impeccable` skill (installed in `.claude/skills`) | planning, layout, polish, accessibility audit |
| Order status | polling first; Server-Sent Events optional | PENDING → CONFIRMED/CANCELLED |

### Infrastructure, testing and observability
| Area | Choice | Used for |
|---|---|---|
| Local runtime | Docker + Docker Compose | Kafka, MySQL databases, all services |
| Kafka viewer | a Kafka web UI container (e.g. Kafka UI or Redpanda Console) | inspecting topics while debugging |
| Unit tests | JUnit 5, Mockito | logic, state machine |
| Integration tests | Testcontainers (Kafka, MySQL), Awaitility | real broker and databases in tests |
| Load / chaos tests | k6 or a Java test harness; `docker compose stop/kill` | flash sale, crash tests |
| Logging | structured JSON logs (Logback) with correlation id | tracing one order end to end |
| Health checks | Spring Boot Actuator (`/actuator/health`) | Docker Compose knows when each service is ready |
| Version control | Git + GitHub | code, README, demo |

## Milestones

Estimated **~10–11 weeks** for everything (the original 8 weeks did not include gateway, auth, frontend and
notifications). Adjust after M2 once you know your real pace.

### M0 — Design and setup (week 1)
- Decide: saga style, topic layout, overselling strategy, outbox method, stuck-order rule (incl. late payment).
- Write: event catalogue (name, fields, producer, consumers), order state machine, tables per service.
- Repo with Maven modules; Docker Compose with Kafka (KRaft) and the MySQL databases; Kafka viewer.
- **Done when:** `docker compose up` starts Kafka and all databases; design doc committed.

### M1 — Order service + outbox (week 2)
- `POST /orders` saves `PENDING` order and `OrderCreated` outbox row in one transaction; `GET /orders/{id}`.
- Polling publisher sends outbox rows to Kafka and marks them sent.
- State machine rejects illegal transitions.
- **Done when:** an integration test (Testcontainers) shows an order creates exactly one Kafka event, even if the app
  restarts between save and publish.

### M2 — Inventory service (week 3)
- Product catalogue endpoints; consume `OrderCreated`; reserve stock without overselling; publish `StockReserved` /
  `StockRejected` via its own outbox.
- **Done when:** concurrent test on the last units shows 0 oversold.

### M3 — Payment service + full saga (week 4)
- Simulated balances; consume `StockReserved`; charge; publish `PaymentSucceeded` / `PaymentFailed`.
- Compensation: `PaymentFailed` → `StockReleased` → order `CANCELLED`; success → `CONFIRMED`.
- **Done when:** happy path and both failure paths pass end-to-end tests.

### M4 — Idempotency and failure handling (week 5)
- Processed-events table in every consumer; retries with backoff; dead-letter topics.
- Stuck-order checker; late `PaymentSucceeded` after cancel → refund.
- Correlation id carried in every event and log line.
- **Done when:** replaying every event twice changes nothing.

### M5 — Proof tests (week 6)
- Crash test: kill Payment during N orders, restart, everything ends CONFIRMED or CANCELLED.
- Duplicate test, outbox crash test, flash-sale test (M orders, small stock).
- Consistency checker: stock taken = stock in confirmed orders; money charged = confirmed totals.
- **Done when:** all tests pass and results are recorded from real runs (no invented numbers).

### M6 — Notification service (week 7)
- Consume `OrderConfirmed` / `OrderCancelled`; store and log "emails"; idempotent; `GET` endpoint for the UI.
- **Done when:** duplicate events produce 0 duplicate notifications.

### M7 — Auth + API gateway (week 7–8)
- Auth: sign up, log in, JWT. Gateway: routes, JWT validation, CORS, rate limit, correlation id injection.
- Services trust the user id forwarded by the gateway; ownership checks (users see only their orders).
- **Done when:** all traffic goes through the gateway; requests without a valid token are rejected.

### M8 — Frontend: customer screens (week 8–9)
- Use `impeccable` to plan (`shape`) before coding.
- Login, product list, place order, order status (PENDING → final), my orders, wallet balance, notifications.
- **Done when:** a full purchase works from the browser, including a cancelled one.

### M8.5 — Sign-up wallets and customer cancellation (added after M8)
- Sign-up publishes `UserRegistered`; Payment opens a welcome wallet (idempotent).
- A customer can cancel their own order while it is PENDING, reusing `OrderCancelled` as the compensation trigger.
- **Done when:** a brand-new account's first order is confirmed, and a pending order cancelled by its customer ends
  with stock released and the wallet unchanged, with the consistency rules still holding.

### M9 — Frontend: admin/demo dashboard (week 9–10)
- Stock and reservations, orders by state (stuck highlighted), dead-letter messages, consistency report, one order's
  event trace.
- `impeccable` `audit` and `polish` pass.
- **Done when:** you can demo a crash test live and watch orders recover on the dashboard.

### M10 — Documentation and resume (week 10–11)
- README: architecture diagram, decisions with their costs, how to run, test results.
- Short demo video; resume bullets using only measured numbers.
- **Done when:** someone else can clone, run `docker compose up`, and reproduce a test.

## Topics to learn just before each milestone
| Milestone | Learn first |
|---|---|
| M0 | microservices trade-offs, database per service, Kafka basics, event design, saga styles, state machines |
| M1 | transactional outbox, Testcontainers with Kafka |
| M2 | InnoDB locking, optimistic vs pessimistic locking, atomic conditional UPDATE |
| M3 | compensation, consumer groups, message keys and ordering |
| M4 | idempotent consumers, retries/backoff, dead-letter topics, timeouts |
| M5 | chaos testing, load testing, reconciliation |
| M7 | JWT, Spring Security, Spring Cloud Gateway |
| M8–M9 | React + TypeScript basics, polling vs SSE, CORS |
