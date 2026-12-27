# Concord — Milestone M7: Auth service and API gateway

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M6 yet, paste
> those first.

---

You are my backend engineering tutor. Below is a description of milestone **M7** of my project **Concord**, which is
already built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after
each section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice,
make me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where
Spring Cloud Gateway / Spring Security (reactive resource server) / JWT (RFC 7519) / JWKS / BCrypt specifics matter,
tell me to check the official docs rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory, Payment and Notification talk through Kafka in a
choreography saga; every order ends `CONFIRMED` or `CANCELLED`, and a consistency checker proves stock, money, events
and notifications add up after every end-to-end test. Until M7 there was no login: services took the customer from an
`X-Customer-Id` header the **client** chose (decision D9), so anyone could act as anyone.

## What M7 delivered

1. **`auth-service`** (8085, `auth_db`): sign up, log in, issue **RS256 JWTs**, publish the public key as **JWKS**.
2. **`gateway`** (8080, Spring Cloud Gateway, reactive): the single entry point. Routes, JWT check, identity headers,
   CORS, rate limit, correlation id.
3. **Ownership:** Order `GET /orders` (my orders) and Payment `GET /wallet` (my balance); someone else's order is 404.
4. **End-to-end proof** (`GatewayIT`): everything through the gateway's port with real tokens.

**"Done when"** (roadmap): all traffic goes through the gateway; requests without a valid token are rejected.
✅ for customer traffic, with one honest limit: the services still listen on their own ports on this machine
(section 7). 97 tests pass on `./mvnw clean install`.

## 1. The request path

```
browser / test ──HTTPS in prod──► gateway :8080
   1. CorrelationIdFilter (WebFilter, first): X-Correlation-Id if safe (1–64 of [A-Za-z0-9._-]) else new UUID;
      set on the request AND the response (also on a 401)
   2. Spring Security (WebFilter): CORS preflight; public? (signup, login, GET products) else
      Authorization: Bearer <jwt> → verify with Auth's public key → 401 if anything is wrong
   3. RateLimitFilter (GlobalFilter): token bucket per user id (per IP without token) → 429 + Retry-After: 1
   4. IdentityHeadersFilter (GlobalFilter): REMOVE client X-Customer-Id / X-User-Role, SET them from sub / role
   5. route: /api/orders/** → order:8081/orders/** (prefix stripped), products → inventory, /api/wallet → payment,
      /api/notifications → notification, /api/auth/{signup,login} → auth; anything else → 404
```
Services didn't change how they identify the caller (they still read `X-Customer-Id`); what changed is **who writes
it**: the gateway, from a verified token.

## 2. Tokens: RS256 + JWKS (decision D10)

```
log-in:   client ─POST /api/auth/login─► gateway ─► auth: BCrypt check → sign JWT with PRIVATE key
                                                      {iss: concord-auth, sub: cust-alice, role: CUSTOMER,
                                                       iat, exp = iat + 15 min, jti}   header {alg: RS256, kid}
use:      client ─Bearer jwt─► gateway: verify signature with PUBLIC key (fetched once from auth's
                               /.well-known/jwks.json, cached; a new kid triggers a refetch), then exp, iss, sub
```
| Choice | Why | Cost |
|---|---|---|
| **RS256** (private key signs, public key verifies) instead of HS256 (one shared secret) | the gateway can verify but **never mint** a token; leaking the gateway's config leaks nothing | key management; slightly slower verification |
| **Verify locally** at the gateway (no call to Auth per request) | Auth isn't on the hot path; proven: with Auth killed, existing tokens still worked | a token **can't be revoked** before it expires → short lifetime (15 min) |
| Minimal claims, **no email** | a JWT is signed, not encrypted: anyone holding it can read it | the UI must ask for profile data separately |
| `alg` pinned to RS256 | refuses `alg: none` and algorithm-confusion tricks (tested) | none worth mentioning |
| No configured key → generate at startup | zero setup locally | every Auth restart invalidates all tokens; two instances would disagree. Production: `JWT_PRIVATE_KEY_FILE` (PEM, tested to give a stable key id) |

Passwords: **BCrypt** (salted, slow on purpose, cost 10). 8–72 characters, because BCrypt only reads 72 bytes, so a
longer password would be silently cut. "Unknown email" and "wrong password" give the same 401 message, and the
unknown case still runs a BCrypt check against a dummy hash, so response time doesn't reveal which emails exist.

## 3. The trust boundary (decision D11)

The most important line in the gateway removes the client's `X-Customer-Id` **before** setting the real one. Without
it, a valid token for bob plus a header `X-Customer-Id: cust-alice` would make Order serve alice's data (proven
below by breaking it on purpose). Public routes carry no identity at all, even if the client sends one.

## 4. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `AccountService`, `User`, `V1__create_users.sql` | sign-up/log-in, BCrypt, unique lower-case email, race → 409 | password storage; user enumeration; timing leaks |
| `SigningKey`, `TokenIssuer`, `JwksController` | RSA key (file or generated), RFC 7638 `kid`, signed JWT, public JWKS | asymmetric signing; key rotation via `kid` |
| `DemoUsers` | demo log-ins with the demo wallet ids, in code (no hash in the repo) | seed data vs secrets |
| `SecurityConfig` (gateway) | public vs protected routes; RS256-only decoder; issuer + subject validators; CORS | stateless resource server; why no CSRF with bearer tokens |
| `CorrelationIdFilter` | id at the edge, also on 401 | WebFilter vs GlobalFilter ordering |
| `RateLimitFilter`, `TokenBucket` | per-user/IP bucket; idle full buckets dropped (a full bucket = a new one) | token bucket; bounded memory |
| `IdentityHeadersFilter` | strip + set identity headers | trust boundaries; header spoofing |
| Order `GET /orders`, Payment `GET /wallet` | "mine" endpoints | ownership by construction (no id to guess) |
| e2e `GatewayIT` | the whole journey through port 8080 only | testing the edge as a black box |

## 5. Tests (results from real runs)

**Auth (8):** sign-up → log-in → token verifies with the published JWKS key (RS256, `sub` = user id, `iss`,
`role`, no `email`, exactly 900 s lifetime); public key has no private part; password stored as `$2a$10$…`, never in
plain text; same email (any case) → 409; wrong password and unknown email → identical 401 detail; invalid email,
7-char and 73-char passwords → 400; demo alice → `sub = cust-alice`; key from PEM file → same `kid` on two loads,
generated keys → different.

**Gateway (9, fake backend that records what a service would receive):** no token → 401 on orders/wallet/notifications,
backend never called; valid token → `/orders/abc` with `X-Customer-Id` = token subject and `X-User-Role`; **forged**
`X-Customer-Id: cust-alice` + `X-User-Role: ADMIN` → backend saw the token's user and `CUSTOMER`; on a public route the
forged headers were removed; expired, wrong issuer, other key, tampered payload, `alg: none`, garbage → all 401;
products/login public, `POST /api/products` → 401; `/api/payments/x`, `/api/balances/…`, `/api/reservations/x`,
`/actuator/env` → 404; correlation id created / kept / replaced when unsafe / present on 401; CORS preflight from
`http://localhost:5173` → allowed, from `https://evil.example` → 403; rate limit (capacity 3): 4th request → 429 +
`Retry-After: 1` (backend called 3 times), other user unaffected, 4th anonymous log-in from the same IP → 429.

**Order / Payment:** `GET /orders` → only mine, newest first, `limit` 1–100, no header → 400; `GET /wallet` → my
balance, unknown → 404, no header → 400.

**End to end, `GatewayIT` (run A, 6 tests, 73.1 s), everything through the gateway's port:**

| Test | What happened |
|---|---|
| Customer journey | alice logs in, browses (public), orders 2 caps with `X-Correlation-Id: m7-journey-1` → **CONFIRMED**; wallet −998.00; "my orders" lists it; notification `ORDER_CONFIRMED`; stored `customer_id = cust-alice` (from the token) and `correlation_id = m7-journey-1` (from the edge into Order and its events) |
| No valid token ("done when") | **15 requests** (no token / garbage / valid token with one char changed × 5 protected routes, each with a forged `X-Customer-Id: cust-alice`) → **all 401**; **0 orders created** |
| Ownership | bob with his own token + forged `X-Customer-Id: cust-alice`: alice's order → 404, `/api/wallet` → **cust-bob**, his orders and notifications don't include alice's; internal routes → 404 |
| New account | sign-up → log-in → empty order list, wallet 404, order → **CANCELLED / PAYMENT_FAILED** (no wallet yet: documented limit) |
| Rate limit | 100 concurrent requests from one user → **43 × 200, 57 × 429**; 1.5 s later → 200 again |
| Auth down | Auth killed: an existing token still → **200** (gateway uses its cached public key); log-in → **500** |
| Consistency checker | OK after every test (e.g. 3 orders, 3 notifications, 13 Kafka records) |

**Full build, run B** (`./mvnw clean install`, from scratch): **97 tests, 0 failures**: Order 27, Inventory 14,
Payment 11, Notification 8, Auth 8, Gateway 9, end-to-end 20 (`GatewayIT` 73.3 s, `ProofIT` 150.1 s,
`SagaEndToEndIT` 103.7 s; the e2e stack now runs six service processes). `GatewayIT` again: journey CONFIRMED,
15 × 401 with 0 orders created, burst **42 × 200 / 58 × 429**, Auth down → token 200 / log-in 500. All M5/M6 proof
tests still pass with the auth service and gateway in the stack.

**I tested the tests:** the identity filter was changed to **keep** a client-sent `X-Customer-Id` and only fill it
from the token when missing (a realistic bug).
- Gateway module: exactly one test failed, `forgedIdentityHeaders_areReplacedOrRemoved`:
  `expected: "user-1" but was: "cust-alice"`.
- End to end (gateway jar rebuilt): `usersSeeOnlyTheirOwnData_evenWithAForgedCustomerHeader` failed:
  `expected: 404 but was: 200`, i.e. **bob read alice's order** by adding one header. Filter restored, all green.

## 6. Trade-offs to discuss

- **Gateway as a single entry point:** one place for auth, CORS, limits and ids; costs an extra network hop and is a
  single point of failure (run several instances behind a load balancer; then the in-memory rate limit counts per
  instance).
- **Services trust a header** instead of each verifying the JWT: simpler services, one place to get security right;
  costs: everything depends on network isolation (defence in depth would also verify the token in each service).
- **No refresh tokens / log-out:** after 15 min the user logs in again; a stolen token works until it expires.
- **Login returns 500 when Auth is down**: the gateway's default for a refused connection; a 503 with a clear message
  (a fallback route) would be friendlier.
- **Public catalogue:** good for browsing, but scrapeable within the rate limit.
- **Reactive gateway** (WebFlux) vs servlet services: good for an I/O-bound proxy; costs a second programming model in
  the codebase (filters return `Mono`).

## 7. What does not work yet

- **Services are still reachable directly** on their ports on this machine, bypassing the gateway (and its header
  stripping). In a deployment only port 8080 would be exposed (private Docker network). Not done yet.
- **New accounts have no wallet**, so their orders fail with `UNKNOWN_CUSTOMER`; a `UserRegistered` event that opens a
  wallet in Payment would fix it.
- No refresh tokens, revocation, password reset, email verification, or account lockout (only the IP rate limit).
- The ADMIN role exists but nothing uses it until M9; no HTTPS locally.

## Topics to teach me from this milestone

1. JWT anatomy; signed vs encrypted; why claims must stay minimal.
2. RS256 vs HS256; JWKS and `kid`; key rotation; what happens to tokens on restart.
3. Stateless auth trade-offs: no revocation, short lifetimes, refresh tokens.
4. Password storage: BCrypt, salts, cost factor, the 72-byte limit; user enumeration and timing attacks.
5. The API gateway pattern: routing, cross-cutting concerns, single point of failure.
6. Trust boundaries and header spoofing; why stripping comes before setting.
7. CORS: what the browser enforces, preflight, why it's not a security boundary for servers; CSRF vs bearer tokens.
8. Rate limiting: token bucket, per user vs per IP, distributed limits (Redis) vs in-memory.
9. Reactive filters (WebFilter vs GlobalFilter) and their order.

Start with a 5-line summary of M7, then topic 1.
