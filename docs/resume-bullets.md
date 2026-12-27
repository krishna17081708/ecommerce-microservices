# Resume bullets (backend roles)

Rule for this file: every number comes from a real test run recorded in this repository. The source is next to each
bullet. If you change a bullet, change it only to another number you can point to; in an interview, expect to be asked
"how did you measure that?" and answer from the cited test.

## Project line

**Concord: event-driven order system** · Java 21, Spring Boot, Kafka, MySQL, Spring Cloud Gateway, React, Testcontainers ·
github.com/krishna17081708/ecommerce-microservices

## Bullets (pick 3–5)

1. **Built a 6-service event-driven order system** (Order, Inventory, Payment, Notification, Auth, Admin + API
   gateway) using a Kafka choreography saga with a transactional outbox and idempotent consumers; in crash tests that
   kill a service process mid-load, **every order still ended CONFIRMED or CANCELLED with 0 consistency violations**
   across all databases and Kafka records.
   *Source:* `ProofIT` (M5 explainer §6: run A, Payment killed with 13 orders pending, 30 accepted → 18 confirmed,
   12 cancelled; checker OK after 90 orders, 344 Kafka records = 344 distinct events).

2. **Prevented overselling with a single atomic conditional `UPDATE`** instead of read-then-write locking: in a flash
   sale of **40 concurrent orders for 5 units, exactly 5 were confirmed and 35 cancelled, stock 0**; 50 orders for 10
   units on 16 threads reserved exactly 10.
   *Source:* `ProofIT` flash sale (M5 explainer §6, runs A and B); Inventory flash-sale test (M2 explainer §5).

3. **Made every consumer idempotent with an inbox table plus business-state checks:** replaying **all 62 Kafka records
   twice** left orders, stock, wallets, payments and notifications **identical for 16 orders**; in one crash run the
   inbox caught **2 real redeliveries** caused by a kill between the database commit and the Kafka offset commit.
   *Source:* `SagaEndToEndIT` replay (M4 explainer §6, M6 explainer §5); `ProofIT` Inventory crash, run B (M5 explainer
   §6).

4. **Secured the edge with an RS256-JWT API gateway** (JWKS verification, identity-header stripping, per-user rate
   limiting, role-based admin route): **15 requests with missing, garbage or tampered tokens and forged identity
   headers → 15 × 401, 0 orders created**; a 100-request burst from one user → 43 × 200 and 57 × 429.
   *Source:* `GatewayIT` (M7 explainer §5, run A).

5. **Built a live operations dashboard (Spring Boot admin service + React)** that reads every Kafka topic and
   dead-letter topic, traces one order's events across services, and runs the consistency rules on the live system; in
   the automated crash demo, **10 orders left stuck while Payment was down all settled 1,143 ms after Payment was
   healthy again**, none cancelled by timeout.
   *Source:* `AdminIT` crash demo (M9 explainer §6; a second run measured 1,156 ms, with 9 of 10 stuck).

## Numbers you can say, and where they come from

| Claim | Number | Source |
|---|---|---|
| Automated tests | 101 module tests + 25 end-to-end + 42 frontend, all passing, also from a fresh clone (126 backend tests in 11 min 44 s) | M9 explainer §6; M10 explainer §3 |
| Crash tests | Order, Inventory, Payment and Notification each killed mid-load (`destroyForcibly`) during 30 order attempts each (attempts made while Order or Inventory is down are refused with 503 or connection refused, by design) | M5, M6 explainers |
| Outbox crash | 5 events saved, 0 in Kafka at the crash, exactly 5 distinct after restart | M5 explainer §6 |
| Notification duplicates | same event 3 times → 1 notification; 6 threads at once → 1 | M6 explainer §5 |
| Order settle time in the browser | confirmed in 1.9 s (alice, 2 caps, manual run) | M8 explainer §7 |

## Do not claim

- Throughput or latency at scale (requests per second, p99): never measured; everything ran on one laptop with one
  Kafka broker and one MySQL server.
- "Exactly-once delivery": delivery is at-least-once; the *effect* is once because consumers are idempotent.
- Production use, real payments, or real users.
