# Concord — Milestone M5: Proof tests

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M4 yet, paste
> those first.

---

You are my backend engineering tutor. Below is a description of milestone **M5** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Kafka consumer-group / Testcontainers / JUnit 5 / MySQL 8.4 specifics matter, tell me to check the official docs rather
than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory and Payment talk through Kafka in a
**choreography saga**; every order must end `CONFIRMED` or `CANCELLED`, with stock and money reconciling. Each service
has a transactional **outbox** (events are saved in the same DB transaction as the business change, then published by
a poller) and an idempotent **inbox** (`processed_events`). M4 added dead-letter topics, a stuck-order timeout and the
"replay every event twice changes nothing" proof. What was missing: proof that the system survives **crashes in the
middle of a flow**, and one **checker** that says, for the whole system at once, "stock and money add up".

## What M5 delivered

1. **`ConsistencyChecker`** (e2e test helper): the four consistency rules of the design (§7), checked against all three
   databases and Kafka after **every** end-to-end test (13 tests, two test classes).
2. **Crash tests**: Payment, then Inventory, then Order is killed (`destroyForcibly`, a real crash) while 30 orders are
   being placed, restarted 2 s later; every accepted order must end final, then the checker runs.
3. **Outbox crash test**: orders whose `OrderCreated` is saved but never published (service killed first) still
   produce exactly one `OrderCreated` each after restart.
4. **Flash-sale test**: 40 orders released at the same instant for 5 sneakers.
5. **Duplicate test**: the M4 replay test is reused, not copied; the checker now also runs after it.
6. **The checker is tested too**: one test breaks each rule by hand in the database and expects the checker to report
   it; and a deliberate code break was run once (section 7).

**"Done when"** (roadmap): all tests pass and results are recorded from real runs. ✅ 64 tests pass on
`./mvnw clean install` (section 6; every number below was printed by a real run).

## 1. The consistency checker (design §7)

```
after each test (@AfterEach):
  settle:  wait until every consumer group has committed to the end of its topics, every outbox is drained,
           and no order is PENDING (or the timeout window + 10 s has passed)
  load:    all orders, items, reservations, products, payments, balances, outboxes, processed_events (root JDBC)
           + every record of the 3 topics + the size of the 3 dead-letter topics (Kafka)
  check:   collect EVERY violation (not just the first), then fail with the whole list
```

| Rule | What is checked exactly |
|---|---|
| 1. Orders end final | no order is still `PENDING` more than timeout (15 s in tests) + 10 s after it was created |
| 2. Stock reconciles | per product: `initial − available = Σ units in COMMITTED + RESERVED reservations`; `CONFIRMED` order ⇔ `COMMITTED` reservation; a `CANCELLED` order's reservation is `REJECTED`/`RELEASED`/`CANCELLED`; reserved units = ordered units; no reservation without an order |
| 3. Money reconciles | `Σ CHARGED payments = Σ CONFIRMED totals`; a `CONFIRMED` order's payment is `CHARGED` with the same amount; a cancelled order is never left `CHARGED` (it must be `REFUNDED`, `FAILED` or a `CANCELLED_BEFORE_CHARGE` marker); per customer: `initial balance − balance = Σ their CHARGED payments` |
| 4. Every event once | every outbox row is published **and** in Kafka (none lost); every Kafka event has an outbox row (none invented); every event a service handles is in its `processed_events` (none skipped; the primary key allows it only once); **each saga step emitted exactly one event per order** (e.g. exactly one `OrderCreated`, exactly one `StockReserved` or `StockRejected`, a `PaymentRefunded` only if the payment is `REFUNDED`); dead-letter topics are empty |

"Initial" stock and balances are read when the checker is created, right after the stack starts (fresh containers,
so that's the seed data).

Why rule 4 is about **effects** and not just the inbox table: the primary key on `processed_events.event_id` makes
"the same id twice in the table" impossible by construction, so checking the table alone would prove nothing. What
matters is that the *work* happened once; the outbox shows every event each step produced, so "exactly one per
order" is the observable proof.

## 2. The crash harness

```
place 30 one-unit orders, one every 50 ms (6 client threads), customers alice/alice/bob/broke, products mug/t-shirt/cap
     │
     ├─ watch a progress table (payments / reservations / orders) until N new rows appear: the service is busy
     ├─ kill the service  → Process.destroyForcibly(): no shutdown hooks, no transaction finished, no offset committed
     ├─ record: orders PENDING at the kill, unpublished Order outbox rows at the kill
     ├─ keep placing orders while it is down (Order or Inventory down → the POST fails: counted as "rejected")
     ├─ wait 2 s, restart the same jar with the same settings, wait for /actuator/health
     └─ every accepted order must end CONFIRMED or CANCELLED; then the checker (rules 1–4)
```
The test **fails if nothing was in flight at the kill** (`pendingAtKill > 0`): a crash after the batch finished
would prove nothing.

Why orders are rejected while Inventory is down: decision D7, Order calls Inventory's catalogue once at creation to
snapshot prices, so creating an order fails (HTTP 503) without Inventory. While Order is down the connection is
refused. A request cut mid-flight is the nasty case: the order **may or may not** have been saved. The checker reads
every order in the database, not just the ones the test knows about, so those are covered too.

## 3. The outbox crash test

```
kill Order → restart it with --concord.outbox.scheduler-enabled=false (the poller is off)
place 5 orders → 5 OrderCreated rows saved, published_at NULL; Kafka has none of them (checked)
kill Order (crash) → restart normally → the poller finds the 5 rows and publishes them
assert: per order, the set of OrderCreated eventIds in Kafka == { the eventId saved before the crash }
```
Switching the poller off makes "died before publishing" **certain** instead of a lucky timing. Copies of the same
eventId would be allowed (at-least-once delivery; the inboxes drop them); a second, *different* `OrderCreated` for the
same order would be a real bug (the order would be reserved twice).

## 4. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `ConsistencyChecker` (e2e) | section 1 | invariants / reconciliation; checking effects, not just tables |
| `ProofIT` (e2e, 6 tests) | flash sale, outbox crash, 3 crash tests, checker self-test | chaos testing; black-box proofs |
| `ConcordStack.restartWith(…)` | restart a killed service with some settings changed for one run; an override **replaces** the same `--key=` (Spring Boot would join repeated options into `"a,b"`) | controlling timing in tests instead of hoping |
| Kafka `session.timeout.ms=6000` in the test stack | a killed consumer never leaves its group; Kafka drops it only when its session expires (default 45 s), and the restarted one waits for that | consumer-group membership; failure detection |
| `ConcordClient` (e2e) | the public HTTP APIs; `tryPlaceOrder` returns empty on 503 / refused / cut connection | testing through the API only |
| `@AfterEach` checker in `SagaEndToEndIT` | the M3/M4 tests (incl. replay) are checked too | one oracle for every test |

## 5. Trade-offs to discuss

- **Checker as a test helper reading all databases** (simplest) vs **an admin endpoint per service** (M9). The helper
  needs root access to one MySQL server, which only exists because of D8 and only in tests; services still can't read
  each other's data. Cost: it can't run against a live deployment yet.
- **Settle first, then check exact equalities.** Without settling, "stock taken = units reserved" can be briefly
  false while an event is in flight. Cost: every test waits for "quiet" (about 2 s each); and an order that stays in
  flight forever is reported by rule 1 instead of by the exact rules.
- **Short Kafka session timeout (6 s) in tests.** Faster recovery after a crash, so orders confirm instead of timing
  out. In production the same setting means a GC pause or network blip longer than 6 s triggers a rebalance (all
  partitions of the group pause briefly). The default 45 s is the opposite trade.
- **Killing the JVM process vs `docker kill` / pulling the network.** Process kill tests "the app died"; it does not
  test a slow or partitioned network, a broker failure or a MySQL failure (see section 8).
- **Deterministic vs random crashes.** The outbox test uses a switch to make the crash point certain; the crash tests
  rely on timing (kill when N rows appeared), so each run hits a slightly different moment. The harness records what
  it actually hit and refuses to pass if nothing was in flight.

## 6. Results from real runs

Machine: Windows 11, Docker Desktop, Testcontainers MySQL 8.4 + Kafka 4.4 (KRaft), services as real jars.
Numbers are from the run's own `[e2e]` lines.

**Run A** (`./mvnw -pl e2e-tests verify`): 13 e2e tests, 0 failures (`ProofIT` 129.1 s, `SagaEndToEndIT` 95.5 s).

| Test | What happened in run A |
|---|---|
| Flash sale | 40 orders for 5 units → **5 CONFIRMED, 35 CANCELLED/OUT_OF_STOCK**, stock 0; 125 Kafka records, 125 distinct events |
| Outbox crash | 5 `OrderCreated` saved, **0 in Kafka at the crash**; after restart **5 records, 5 distinct eventIds, each equal to the saved one**; all 5 CONFIRMED |
| Payment crash | killed after 3 new payments; **13 orders PENDING** and 9 unpublished Order outbox rows at the kill; 30 accepted, 0 rejected; restart 7.9 s; 18 CONFIRMED, 12 CANCELLED/PAYMENT_FAILED |
| Inventory crash | killed after 4 new reservations; **7 PENDING** at the kill; 7 accepted, **23 rejected** (503 while Inventory was down, D7); restart 7.8 s; 4 CONFIRMED, 3 PAYMENT_FAILED |
| Order crash | killed after 8 new orders; **8 PENDING**, 5 unpublished outbox rows at the kill; 8 accepted, 22 rejected (connection refused); restart 7.9 s; 4 CONFIRMED, 4 PAYMENT_FAILED |
| Checker self-test | stock +1 → rule 2 reported; alice's balance −1 → rule 3 reported; a `processed_events` row deleted → rule 4 reported; each undone afterwards |
| After all of `ProofIT` | checker OK: 90 orders (35 OUT_OF_STOCK, 19 PAYMENT_FAILED, 36 CONFIRMED), 344 Kafka records = 344 distinct events |
| M4 replay (+ checker) | 62 records replayed twice, state unchanged for 16 orders; checker OK afterwards: 186 Kafka records, 62 distinct, **134 duplicates skipped by the inboxes** |
| M3/M4 tests (+ checker) | all passed; checker OK after each (e.g. after the timeout test: Payment ended `CANCELLED_BEFORE_CHARGE`) |

Observations from run A:
- **No order timed out** in the crash tests: with the 6 s session timeout the restarted services caught up in seconds,
  well inside the 15 s order timeout. (The timeout path itself is covered by the M4 test with Payment down.)
- **No duplicate was produced by a crash in run A**: Kafka records = distinct events in every crash test, and the
  inboxes skipped 0 duplicates. The window where a crash causes redelivery (DB commit done, Kafka offset not yet
  committed; or Kafka acknowledged, outbox row not yet marked) is a few milliseconds, and run A's kills missed it.

**Run B** (`./mvnw clean install`, everything from scratch): **64 tests, 0 failures**: Order 26, Inventory 14,
Payment 11, end-to-end 13 (`ProofIT` 128.0 s, `SagaEndToEndIT` 98.0 s). The kills landed at different moments:

| Test | What happened in run B |
|---|---|
| Flash sale / outbox crash | same results as run A (5 CONFIRMED + 35 OUT_OF_STOCK; 5 saved → 0 in Kafka → 5 distinct, all CONFIRMED) |
| Payment crash | killed after 4 payments; **15 PENDING**, 10 unpublished outbox rows; 30 accepted; 18 CONFIRMED, 12 PAYMENT_FAILED |
| Inventory crash | killed after 6 reservations; **11 PENDING**; 12 accepted, 18 rejected; 6 CONFIRMED, 6 PAYMENT_FAILED; **the inboxes skipped 2 duplicates** |
| Order crash | killed after 8 orders; **8 PENDING**, 1 unpublished outbox row; 8 accepted, 22 rejected; 4 CONFIRMED, 4 PAYMENT_FAILED |
| After all of `ProofIT` | checker OK: 95 orders (35 OUT_OF_STOCK, 22 PAYMENT_FAILED, 38 CONFIRMED), 367 Kafka records = 367 distinct events, 2 duplicates skipped |

**The crash-induced duplicate, caught live (run B):** the restarted Inventory logged
`Duplicate OrderCreated <eventId> for order <orderId> ignored` twice. The killed Inventory had already **committed**
those two reservations in MySQL but died **before committing the Kafka offsets**, so Kafka delivered the two
`OrderCreated` records again to the new process. The inbox (`processed_events`) recognised the event ids and skipped
them; the checker confirmed exactly one `StockReserved` per order and stock reconciled. This is the at-least-once
window from M1/M4 happening for real, not simulated. Because it depends on timing, it happened in one run of two;
the replay test is what proves duplicates on **every** run.

## 7. I tested the tests

- **Code broken on purpose:** in Inventory's `OrderCancelled` handler, the line that gives the units back
  (`products.giveBack(…)`) was commented out, the jar rebuilt, `ProofIT` run. Result (real run): flash sale and outbox
  crash **passed** (they cancel nothing that was reserved); **the three crash tests failed, but not on their own
  assertions**: every order still ended final; the **checker** failed them with rule 2, e.g. after the Payment crash
  `cap-black: initial 30 - available 20 = 10 taken, but COMMITTED/RESERVED reservations hold 6` (4 caps leaked by the
  4 failed-payment cap orders), and the checker self-test failed at its first "must be clean" check. Line restored,
  everything green again.
- Lesson: "every order ended final" alone would have passed a system that **leaks stock on every cancellation**. The
  reconciliation is what catches it.
- The permanent checker self-test (`checkerReportsBrokenRules`) breaks rules 2, 3 and 4 in the database on every run.
  Rule 1 can't be faked that way: a hand-made old `PENDING` order is cancelled by the timeout checker within a second,
  which is exactly what rule 1 is about.

## 8. What does not work yet

- The checker runs only in tests (root DB access); an admin endpoint per service is planned for M9.
- Crashes are process kills only: no network partition, slow network, broker or MySQL failure tests yet (e.g.
  `docker pause` on Kafka); no load test with thousands of orders (k6 or similar).
- The crash-induced duplicate path is hit only by luck (once in two runs, section 6); hitting it every time would
  need a hook inside the service (e.g. crash right after the DB commit and before the offset commit), which the
  black-box tests avoid. The replay test covers duplicates deterministically.
- Crash tests run one kill at a time, never two services at once.

## Topics to teach me from this milestone

1. Invariants and reconciliation: why "every order is final" is not enough.
2. Chaos testing: what `destroyForcibly` simulates and what it doesn't.
3. Kafka consumer groups after a crash: session timeout, heartbeats, rebalancing; the 45 s vs 6 s trade-off.
4. Black-box testing of distributed systems; waiting for "settled" instead of sleeping.
5. Making a crash point deterministic (the outbox switch) vs random crash timing; refusing vacuous passes.
6. The unknown-outcome request: a POST cut mid-flight; why the checker reads the database, not the client's list.
7. Mutation testing by hand: breaking code to prove a test can fail.
8. Why "processed once" must be checked on effects (outbox events), not on a table with a primary key.

Start with a 5-line summary of M5, then topic 1.
