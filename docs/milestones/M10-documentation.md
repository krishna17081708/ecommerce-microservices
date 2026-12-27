# Concord — Milestone M10: Documentation, reproducibility and resume

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M9 yet, paste
> those first.

---

You are my engineering tutor. Below is a description of milestone **M10** of my project **Concord**, which is already
built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after each
section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every choice, make me name
its **cost**. Don't invent details about my project that aren't here; say you don't know instead. Where Docker
Compose, Maven or Testcontainers specifics matter, tell me to check the official docs rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory, Payment and Notification talk through Kafka in a
choreography saga; every order ends `CONFIRMED` or `CANCELLED`. Each service writes its events through a
**transactional outbox**, deduplicates what it reads with an **inbox**, and owns its own MySQL database. M5 proved the
guarantees with crash tests and a consistency checker; M7 added Auth and a gateway; M8/M8.5 the customer screens;
M9 an admin service and a live Operations dashboard.

M10 writes no new feature. Its job is to make the project **understandable and reproducible by someone else**, and to
turn the measured results into resume lines that survive an interviewer asking "how did you measure that?".

**Done when** (ROADMAP): someone else can clone the repository, run `docker compose up`, and reproduce a test.

## What M10 delivered

1. **`README.md`** at the root (there was none; `frontend/README.md` even pointed to it): what Concord is, a Mermaid
   architecture diagram (gateway, six services, four topics + dead-letter topics, one database per service, the
   frontend), the 23 decisions with the cost of each, prerequisites, exact run steps, ports, demo accounts, how to run
   the tests, test results copied from real runs, and what does not work yet.
2. **`scripts/concord.sh`**: `start | stop | status [service…]` for the seven JVMs. It reads the database password
   from `.env`, starts each jar with `java -jar`, writes logs and process ids to `logs/` (git-ignored), and waits until
   every `/actuator/health` says UP. `stop payment` / `start payment` is the crash demo's off-camera command.
3. **Configurable host ports**: `docker-compose.yml` now reads `MYSQL_PORT`, `KAFKA_PORT` and `KAFKA_UI_PORT` (defaults
   unchanged: 3307, 9094, 8090), including Kafka's advertised listener, and `.env.example` lists them commented out.
4. **`docs/demo-script.md`**: a 2–3 minute shot list for the demo video, with the off-camera commands.
5. **`docs/resume-bullets.md`**: five bullets, each with the test and explainer its numbers come from, plus a list of
   things *not* to claim.
6. **A reproducibility check on a fresh clone** (section 3).

## 1. Why a README is an engineering artefact, not decoration

A reviewer (or interviewer) opens the README first and usually only that. It has to answer, in order: *what is this,
how is it built, why this way, does it work, can I run it.* The decisions table is the part that separates it from a
tutorial project: every choice is paired with what it costs (for example the polling outbox costs up to one poll
interval of delay; the choreography saga spreads the flow over four services). The full reasoning stays in
`docs/design.md`; the README links to it instead of copying it, so there is one place to update.

Choices in the README itself:

- **Mermaid, not an image.** GitHub renders it, it is diff-able text, and it can't drift silently from a lost source
  file. Cost: the layout is automatic and less pretty than a hand-drawn diagram; tools that don't render Mermaid show
  the source.
- **Results only from real runs, each pointing to the explainer that recorded it.** Cost: numbers vary between runs
  (crash timing is random), so the README shows the run, not a "typical" value.
- **A "What does not work yet" section.** Cost: it lists weaknesses openly. Benefit: an interviewer finds them anyway,
  and knowing them is itself the signal.

## 2. Making "clone and run" actually work

What already existed (checked, not assumed): `.env.example` with placeholder passwords and `.env` git-ignored;
`infra/mysql/init/01-create-databases.sh` creates all six databases (`auth_db`, `order_db`, `inventory_db`,
`payment_db`, `notification_db`, `admin_db`), each with a user that can only touch its own; `infra/kafka/create-topics.sh`
creates `order.events`, `inventory.events`, `payment.events`, `auth.events` and their four `.DLT` twins;
`.gitattributes` forces LF line endings on `*.sh` and `mvnw`, which matters because those scripts run inside Linux
containers even when the repository is cloned on Windows (a CRLF line ending breaks `#!/bin/sh` scripts).

What was missing, and what M10 added:

| Gap | Fix | Cost |
|---|---|---|
| No root README; the frontend README pointed to one | `README.md` | one more document to keep in step with the code |
| Starting seven services needed the DB password in each JVM's environment, by hand | `scripts/concord.sh` (bash; Git Bash on Windows) | a script to maintain; it is not a process supervisor (no auto-restart) |
| Host ports fixed in `docker-compose.yml`: a machine with 3307/9094/8090 taken (or a second copy of the stack) couldn't start it | ports read from `.env` with the old values as defaults | three more variables; Kafka's advertised listener must use the same port, so it reads the same variable |
| The gateway's port 8080 is taken on my own machine (an Oracle listener) | `GATEWAY_PORT` in `.env`, read by the script; the frontend's `frontend/.env.local` documented | the frontend's API address is set separately (Vite reads its own env files) |

Why the services are **not** added to `docker-compose.yml` as containers: they would need Dockerfiles, image builds
and in-network URLs for every service, and the e2e tests already prove the jars run against fresh infrastructure.
Cost: "run the stack" is two steps (compose, then the script) instead of one, and the services' ports are reachable
from the host (the trust boundary of D11 is documented as not yet enforced).

**Compose project names.** `docker-compose.yml` sets `name: concord`, so every copy of the repository would share the
same containers and volumes. `docker compose -p <other name>` gives a copy its own containers and volumes; together
with different ports that lets two stacks exist side by side without touching each other's data.

## 3. The reproducibility check (results)

All on 27 Dec 2026, Windows 11, Docker Desktop (engine 29.6), JDK 23.0.1, Node 24.15. The clone was made from the
local repository at commit `94380d9` (M9) into `D:/claude-tmp/m10-clone`; my M10 file changes were copied into it
for the compose part.

**Step 1: build and every test from the clone, no setup** (`./mvnw clean install`; Testcontainers starts its own
MySQL and Kafka, so no `.env` or compose stack is needed for the tests): **BUILD SUCCESS in 11 min 44 s; 126 tests,
0 failures**: Order 34, Inventory 14, Payment 16, Notification 8, Auth 12, Admin 7, Gateway 10, end-to-end 25
(`AdminIT` 3 in 78.6 s, `GatewayIT` 8 in 96.5 s, `ProofIT` 7 in 153.1 s, `SagaEndToEndIT` 7 in 104.0 s). The
same counts as M9's run, which is the point: a stranger gets the same suite passing.

Numbers from that run's `[e2e]` lines (they vary between runs because crash timing does):

| Test | Result |
|---|---|
| flash sale | 40 orders for 5 units → 5 CONFIRMED, 35 OUT_OF_STOCK; 125 Kafka records, 125 distinct |
| outbox crash | 5 saved, 0 in Kafka at the crash, 5 distinct after restart, all CONFIRMED |
| Payment crash | 18 PENDING at the kill; 30 accepted; restart 7,253 ms; 18 CONFIRMED, 12 PAYMENT_FAILED |
| Inventory crash | 8 PENDING; 8 accepted, 22 refused; restart 7,409 ms; 4 CONFIRMED, 4 PAYMENT_FAILED |
| Order crash | 8 PENDING, 4 unpublished outbox rows; 8 accepted, 22 refused; restart 7,257 ms |
| Notification crash | 23 PENDING; 30 accepted; restart 6,782 ms; 121 orders → 121 notifications |
| after `ProofIT` | checker OK: 121 orders, 483 Kafka records = 483 distinct events, **1 duplicate skipped by an inbox** (a crash-induced redelivery happened in this run) |
| replay twice | 62 records twice; 16 orders and 16 notifications unchanged; 166 duplicates skipped |
| `GatewayIT` | 15 × 401 and 0 orders; burst 43 × 200 / 57 × 429; new account's wallet visible 1,150 ms after sign-up |
| `AdminIT` crash demo | 10 of 10 stuck; recovered 1,171 ms after Payment was healthy; 20 demo orders placed in 1,559 ms |

**Step 2: frontend from the clone:** `npm ci` then `npm test`: 6 files, **42 tests passed**; `npm run build` OK.

**Step 3: the `docker compose` path, isolated from my own stack.** In the clone: `cp .env.example .env`, plus
`MYSQL_PORT=3317`, `KAFKA_PORT=9095`, `KAFKA_UI_PORT=8091`, `GATEWAY_PORT=8098` (my own stack holds the default
ports, and an Oracle listener holds 8080), then `docker compose -p concord-m10check up -d`:

- mysql and kafka healthy, `kafka-init` exited 0; topics listed: the four topics and four `.DLT` topics;
- `SHOW DATABASES`: the six `*_db`; users `admin_svc` … `payment_svc`;
- `bash scripts/concord.sh start`: all seven UP **32 s** after the command;
- through the gateway: alice ordered 2 caps → PENDING at 1 s, **CONFIRMED at the 2 s poll**; wallet 50,000.00 →
  49,002.00; a customer token on `/api/admin/overview` → 403; admin `/api/admin/consistency` → consistent, 6 rules OK;
- `stop payment` → 10 demo orders (placed in 376 ms) → all 10 PENDING and listed as stuck; report not consistent, 3
  rules UNKNOWN; `start payment` → healthy 10 s after the command; the 10 orders settled **15–20 s after Payment was
  healthy** (polled every 5 s: still 10 pending at 20:40:19, 0 at 20:40:24; see below); report consistent again, all six rules OK (11 orders: 8 confirmed, 3 cancelled);
- `stop` all, `docker compose -p concord-m10check down -v`. My own `concord` containers were running the whole time
  and were not touched.

**Something the check taught me:** in the e2e test, recovery takes ~1.2 s after Payment is healthy; by hand it took
15–20 s. The difference is Kafka's consumer **session timeout**. `scripts/concord.sh stop` on Windows kills the JVM
without a clean shutdown, so the old Payment consumers never send "leave group"; Kafka only drops them when their
session expires (45 s by default), and only then gives the partitions to the restarted process (its log shows
"partitions assigned" at 20:40:19, ~15 s after it was healthy). The e2e stack sets `session.timeout.ms=6000` exactly
for this (design §11); the services' own `application.yml` keeps Kafka's default. The demo script now says so.

## 4. The demo video plan

The video can't be produced by code, so M10 delivers its script (`docs/demo-script.md`): a customer order confirmed;
the Operations dashboard; Payment stopped off-camera; 10 demo orders turning stuck; the report saying "Cannot tell"
instead of "Consistent"; Payment restarted and the orders settling; one order's trace; the report back to
"Consistent". Two decisions in it:

- **Record on a fresh volume** (a second clone with its own compose project), because my everyday data honestly reports
  "Inconsistent" for known reasons (M9 §8). Wiping it to make a nice video would hide the fact that the report works.
- **Restart Payment within 2 minutes**, Order's pending timeout (D3). After that, stuck orders are cancelled and
  compensated, which is correct but a different story.

## 5. Resume bullets that survive questions

Rules used for `docs/resume-bullets.md`:

- every number is from a recorded test run, with its source next to it;
- say what was measured, on what: "40 concurrent orders for 5 units → exactly 5 confirmed", not "handles high
  concurrency";
- **don't claim what wasn't measured**: no throughput, no p99 latency, no "scalable", no "exactly-once delivery"
  (delivery is at-least-once; idempotent consumers make the *effect* once).

## 6. Trade-offs to discuss

- **A start script vs containerising the services:** less to build now; costs a two-step start and no isolation.
- **Ports from `.env`:** flexible for others; costs more configuration to explain, and the frontend needs its own.
- **Linking to `design.md` instead of copying it:** one source of truth; costs the reader a click.
- **Honest results (run-to-run variation shown):** credible; costs neat round numbers.

## 7. What does not work yet

- No video yet: only its script. Recording is a manual step.
- `scripts/concord.sh stop` uses the process ids it saved; a service started another way isn't known to it. On
  Windows it is a hard kill, so a stopped consumer's partitions wait for Kafka's session timeout (45 s) before a
  restarted one gets them.
- The services still run as host JVMs, not containers; nothing restarts a crashed one automatically.
- Everything from M9 §8 still applies (admin views unauthenticated inside the network, event log never trimmed,
  duplicate `X-Correlation-Id` response header).

## Topics to teach me from this milestone

- What a good README for a backend project contains, and how interviewers read one.
- Docker Compose: project names, `.env` interpolation and defaults (`${VAR:-default}`), volumes and init scripts that
  run only on an empty volume.
- Kafka advertised listeners: why the port a client uses must match what the broker advertises.
- Line endings (`.gitattributes`, CRLF vs LF) and why they break shell scripts in containers.
- Reproducible builds and tests: Testcontainers vs a shared dev stack.
- Writing measurable resume bullets (the "X by doing Y, measured as Z" pattern) without overstating.
