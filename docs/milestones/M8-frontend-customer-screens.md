# Concord — Milestone M8: Frontend, customer screens

> **How to use this file:** paste everything below the line into ChatGPT. If ChatGPT hasn't seen M0–M7 yet, paste
> those first.

---

You are my engineering tutor. Below is a description of milestone **M8** of my project **Concord**, which is already
built and tested. Explain it to me so I can defend every part in an interview. Go section by section; after each
section, ask me **one** question and wait; if I'm wrong, give a hint before the answer. For every design choice, make
me name its **cost**. Don't invent details about my code that aren't here; say you don't know instead. Where React 19,
React Router, Vite, the Fetch API, CORS, Web Storage or WCAG specifics matter, tell me to check the official docs
rather than guessing.

## Context

Concord is an event-driven e-commerce order system: Order, Inventory, Payment and Notification talk through Kafka in a
choreography saga; every order ends `CONFIRMED` or `CANCELLED`. M7 added an auth service (RS256 JWTs, 15-minute
tokens, no refresh tokens) and a gateway (the only entry point: JWT check, identity headers, CORS for
`http://localhost:5173`, rate limit, `X-Correlation-Id`). Until M8 the only "client" was test code and curl.

The project is a backend portfolio piece, so the frontend's job is to **make the backend visible**: an interviewer
should be able to watch one order travel through four services and see why it ended the way it did.

## What M8 delivered

1. **`frontend/`**: React 19.3 + TypeScript 7.1 + Vite 8.4, React Router 8.5 (declarative mode). No UI library, no
   state library, no data-fetching library.
2. **Screens:** log in / sign up, catalogue with live stock, order slip → place order, **order status (the hero)**,
   my orders, wallet, my notifications, not found.
3. **Everything goes through the gateway** (`VITE_API_BASE_URL`, default `http://localhost:8080`); the browser never
   calls a service port.
4. **Error handling for the cases the backend really produces:** 401 → back to log-in with a reason; 429 → wait
   `Retry-After`; 503 when Inventory is down → "no order was created"; ProblemDetail bodies shown as title + detail;
   gateway unreachable → its own message.
5. **Product photos:** one photo per product (free Pexels stock photos, credited in
   `frontend/src/assets/products/CREDITS.md`) in the catalogue rows and as thumbnails in the order lines.
6. **Design** done with the `impeccable` skill: a written product brief (`frontend/PRODUCT.md`), a direction chosen
   from rolled options ("Watchmaker's catalogue"), a direction contract, a detector scan and a fresh-context finish
   review.
7. **Tests:** 29 Vitest tests (domain logic, API client, whole screens with a fake API) — no backend code changed.

**"Done when"** (roadmap): a customer can sign up, log in, browse, order, and watch the order status change; screens
are accessible and responsive.

## 1. The request path from the browser

```
browser (localhost:5173)
  → fetch  http://localhost:8080/api/...   Authorization: Bearer <jwt>
  → gateway: CORS check, JWT check, identity headers, rate limit, correlation id
  → service → response (+ X-Correlation-Id, exposed to JS through CORS)
```

- **One small client** (`src/api/client.ts`): `request(path, {method, token, body, signal})` adds the token, parses
  JSON, and turns a non-2xx into an `ApiError {status, title, detail, retryAfterSeconds, correlationId, body}`. A
  failed `fetch` (gateway down, CORS refused) becomes a `NetworkError`.
- **401 handling:** if a request that *carried a token* gets 401, a registered listener signs the user out with reason
  `expired`, and the app sends them to log-in. A 401 from the log-in form itself (wrong password) does not.
- **Correlation id:** the client still reads it from the response header (the gateway **and** the Order service
  both add it, so the browser sees `id, id`; the client keeps the first value, a backend follow-up, §9), but the
  pages **don't show it**. A first version printed it on the order page and in error boxes so I could search the
  logs during a demo; I removed it because a customer has no use for it. The id is still stored on the order and in
  every service's log lines, so tracing works from the backend side (the M9 admin screens are the place for it).
- **Typed endpoints** (`src/api/concord.ts`): `signUp`, `logIn`, `listProducts`, `placeOrder`, `getOrder`,
  `listMyOrders`, `getWallet`, `listMyNotifications`. Types mirror the services' response records.

## 2. The session (decision D15: token in `sessionStorage`)

- After log-in the JWT and email are kept in `sessionStorage` (per tab, gone when the tab closes).
- The client **reads** the token's payload (`sub`, `exp`) but never verifies it: verification is the gateway's job,
  and the browser has no reason to trust itself. A timer signs the user out at `exp`, so the 15-minute limit shows as
  "Your session ended (tokens last 15 minutes)" instead of a random failure.
- **Cost:** any script running on the page (an XSS bug) can read `sessionStorage`. The safer option is an
  `httpOnly` cookie, but that needs backend changes (the gateway would set the cookie) and then CSRF protection,
  because browsers send cookies automatically. Bearer tokens in a header are not sent automatically, which is why M7
  needed no CSRF token.
- **Bug found while testing in the browser:** log out as alice from an order page, log in as broke → the app
  "returned" broke to alice's order (404). Fixed: after a deliberate log-out the next log-in starts at the catalogue;
  only an *expiry* returns you to where you were. A regression test covers it (§7).

## 3. Watching an order (decision D16: polling with backoff, not SSE)

The order page polls `GET /orders/{id}` until the status is final:

| Time since start | Poll every |
|---|---|
| under 10 s | 0.5 s |
| under 60 s | 1 s |
| after that | 2 s |

- A **429** waits the `Retry-After` the gateway sent; network errors and 5xx retry; 404 stops (not your order or
  not found). An `AbortController` cancels the request when you leave the page.
- After the order is final, the page polls `GET /notifications` (up to 15 × 1 s) to find the notification for this
  order, because the Notification service consumes the outcome event *after* the order is final.
- **Why polling:** the backend has no push endpoint, and the saga usually settles in 1–2 s, so a few cheap GETs are
  enough. **Cost:** wasted requests while nothing changes, up to one interval of delay, and load that grows with
  watchers. SSE or WebSockets would push the change but need a new endpoint that listens to Kafka and holds
  connections open (and a gateway route that streams).
- **My orders** re-polls every 2 s only while some order on the page is still `PENDING`.

## 4. Showing only what the backend proves (decision D17)

The page draws five steps: **Order accepted → Inventory → Payment → Outcome → Notification**. The API only returns the
order's final status and `cancelReason`, so each step is drawn from what that status *proves*, never guessed:

| Final status | Inventory | Payment |
|---|---|---|
| `PENDING` | waiting | waiting |
| `CONFIRMED` | reserved (done) | charged (done) |
| `CANCELLED / OUT_OF_STOCK` | failed | skipped (never asked) |
| `CANCELLED / PAYMENT_FAILED` | reserved, then **released** (compensated) | failed, nothing taken |
| `CANCELLED / TIMEOUT` | unknown | unknown |

- The notification step is "done" only when the notification was actually found by `GET /notifications`; after 15 s
  without it, the page says it isn't there yet instead of pretending.
- If the wallet is missing (new accounts) or below the total, the cancelled page explains which.
- **Timings:** the tab that placed the order records, with the browser's own clock, when you pressed Place order,
  when the POST returned and when polling first saw the final status ("Settled 1.9 s after you pressed Place order").
  The server's `createdAt` is never mixed in, so a clock difference between machines can't distort the numbers.
  **Cost:** timings exist only in the tab that placed the order; other orders say "not timed in this tab".
- Each step uses a **mark shape** as well as colour (filled = done, hollow = waiting, struck = failed, half =
  compensated, dash = skipped, dotted = unknown) plus hidden text for screen readers, so colour blindness doesn't hide
  the outcome.

## 5. Design (with the `impeccable` skill)

- **Brief first:** `frontend/PRODUCT.md` records who uses it (an interviewer watching a demo; the student presenting),
  what must be visible (saga steps, order id) and what to avoid (generic shop look, gimmicks).
- **Direction:** three rounds of rolled options; chosen: **"Watchmaker's catalogue"**: porcelain ground, ink type,
  one blued-steel colour for actions and running time, Bodoni Moda (display) + Hanken Grotesk (text), one-pixel seams
  instead of cards and shadows. The signature is a **chronograph** on the order page: its hand sweeps while the order
  is `PENDING` and stops at the measured settle time. With `prefers-reduced-motion` the hand doesn't sweep.
- **Accessibility:** measured contrast for every text colour pair (lowest 5.3:1, most ≥ 6.0:1; WCAG AA needs 4.5:1);
  visible focus ring; skip link; status changes announced (`aria-live`); route changes move focus to the main
  content; buttons have names ("One more Black Cap"); fonts self-hosted (including the ₹ glyph).
- **Responsive:** checked at 1440 × 900, ~720–900 px and 375 × 812; no horizontal scroll on mobile.

- **Audit, from real runs:**
  - `impeccable detect` found nothing in the source.
  - On the live log-in page it flagged one oversized headline, which I fixed; a re-scan found nothing.
  - A fresh-context reviewer (a separate agent that never saw my build decisions) compared screenshots of the
    running app with the direction brief. Its verdict was **"fix"**, with five findings:
    1. The catalogue was missing the promised "last order" dial.
    2. At phone width the chronograph sat below the whole step list.
    3. The stopped hand covered the green/red outcome mark.
    4. The status word went above the 6rem display limit.
    5. Ids rendered in whatever monospace font the computer had installed.
  - All five were fixed. The first re-check found the small dial's mark still too small and a counterweight that
    looked like a second pin. Both were fixed, and the final verdict was **"ship"**.
  - The reviewer's optional ideas were not done: a minute sub-dial for orders over 60 s, numerals on the dial, and
    the order reference on the dial face. Above 60 s the hand wraps, so marks can sit on top of each other.

## 6. Components and what each one teaches

| Component | What it does | Concept |
|---|---|---|
| `api/client.ts` | fetch wrapper, `ApiError`/`NetworkError`, 401 listener, correlation id (read, not shown) | error modelling at a boundary; ProblemDetail (RFC 9457) |
| `domain/productPhotos.ts`, `components/ProductPhoto.tsx` | product id → bundled photo + crop; initial-letter plate when none | static assets in a bundler; graceful fallback when data and assets disagree |
| `auth/AuthContext.tsx`, `auth/jwt.ts` | session in `sessionStorage`, sign-out at `exp`, sign-out reason | where to keep tokens; decode vs verify |
| `App.tsx` `RequireAuth` | protected routes, remembers where you were going | client-side guards are UX, not security (the gateway is the security) |
| `hooks/useOrderWatch.ts` | polling with backoff, Retry-After, abort, notification lookup | polling vs push; cancellation; respecting server back-pressure |
| `domain/saga.ts` | final status → proven steps | derived state; not showing what you can't prove |
| `domain/money.ts` | `Intl` INR formatting; totals summed in paise | floating-point money bugs |
| `domain/errors.ts` | status code → human title/body per context | mapping technical errors to user language |
| `domain/timeline.ts` | per-order browser-clock timings | clock skew between machines |
| `components/Chronograph.tsx` | SVG dial, `requestAnimationFrame` while pending | animation cost; `prefers-reduced-motion` |
| `test/fakeApi.ts` | stubs `fetch` with routed responses, records calls | testing UI against a contract, not a live server |

## 7. Tests (results from real runs)

**Automated (Vitest 5.1 + Testing Library + jsdom): 29 tests, 5 files, all passing.**
- `saga.test.ts` (8): each final status → the right step marks; notification found / given up; wallet explanations.
- `money.test.ts` (3): INR formatting; summing in paise (no `0.1 + 0.2` errors).
- `client.test.ts` (7): JSON + correlation id; ProblemDetail → `ApiError`; 429 `Retry-After`; 401 listener only
  when a token was sent; network failure → `NetworkError`; duplicated `X-Correlation-Id` → first value.
- `screens.test.tsx` (9): log-in redirect + demo log-in; wrong password; **after log-out the next log-in starts at
  the catalogue**; order slip posts only product ids + quantities; over-stock warning; 503 message; order page polls
  `PENDING → CONFIRMED` and finds the notification (and does **not** print the correlation id); no-wallet
  cancellation; someone else's order → "No such order".
- `productPhotos.test.tsx` (2): every product in the demo seed has a photo; an unknown product gets an initial
  plate instead of a broken image.

**I tested a test:** the log-out fix was reverted to the old line → exactly that test failed (`1 failed | 8 passed`);
fix restored → all green.

**Type check and build:** `tsc -b` clean; `npm run build` OK (JS 296 kB, 93 kB gzipped; CSS 23 kB; four font files 94 kB). `oxlint`: 0 errors, 4 warnings (React
fast-refresh hints on context files and one `setState` in an effect).

**Manual, in a real browser against the real backend** (all six services + Kafka + MySQL running):

| Flow | What happened |
|---|---|
| alice, 2 × Black Cap | **CONFIRMED in 1.9 s** (browser clock); "accepted" at +0.3 s; wallet ₹45,503 → ₹44,505 in the top bar; notification `ORDER_CONFIRMED` found |
| alice, 7 × Flash-sale Sneakers (5 in stock) | warning before ordering; **CANCELLED / out of stock in 1.2 s**; payment step "skipped"; wallet unchanged |
| broke (₹0 wallet), 1 mug | **CANCELLED / payment failed in 1.1 s**; "The wallet holds ₹0.00, less than the ₹349.00 total"; stock step "released" |
| New sign-up | short-password hint; account created; "No wallet yet"; order → **CANCELLED / payment failed in 1.7 s** with the no-wallet explanation and notification `ORDER_CANCELLED` |
| Ownership | broke opening alice's order URL → "No such order" (404) |
| Correlation id | (while the UI still showed it) the id `aff1d947-…` found in the logs of Inventory (2 lines: reserved, then released), Payment (2), Order (1), Notification (1) |
| Real 401 | token payload edited in `sessionStorage` → gateway 401 → back to log-in with "Your session ended…"; after log-in returned to My orders |
| Real 503 | Inventory process killed → Place order → "Products can’t be checked right now. The Inventory service is not answering, so no order was created." |
| Recovery | Inventory restarted; the same order retried → `PENDING` while Inventory's Kafka consumer re-joined its group → **CONFIRMED after 16.6 s**; wallet −₹999 |
| Photos (after removing the correlation id) | catalogue shows all five plates; alice orders 1 mug → **CONFIRMED in 2.7 s**, mug thumbnail in the order lines, no correlation id anywhere on the page; mug stock 100 → 99 |
| Responsive | 1440 × 900, ~720–900 px, 375 × 812: no overlap, no horizontal scroll |

**Local quirk (not a project change):** on my machine port 8080 is taken by an Oracle database listener, so for the
browser run the gateway ran with `SERVER_PORT=8088` and the frontend used `frontend/.env.local`
(`VITE_API_BASE_URL=http://localhost:8088`, not committed). Project defaults stay 8080.

## 8. Trade-offs to discuss

- **React + Vite, no UI kit:** fast dev server, typed props, nothing to fight; costs: every component (stepper,
  copy button, focus handling) written and tested by hand.
- **No data-fetching library** (React Query/SWR): fewer dependencies and the polling logic is visible for an
  interview; costs: no shared cache, manual loading/error state, re-fetches on every visit.
- **Token in `sessionStorage`** vs `httpOnly` cookie: simple and CSRF-free; readable by XSS (D15).
- **Polling** vs SSE/WebSockets: no backend change; wasted requests and up to one interval of delay (D16).
- **Steps derived from the final status** (D17): honest, but the page can't show *when* Inventory or Payment acted;
  a per-order event history endpoint would.
- **Photos matched in the frontend by product id** (bundled, ~110 KB in all): no backend change and they load with the
  app; costs: a product added in the database later has no photo until someone adds a file and a line of code. An
  `imageUrl` column in Inventory (plus file storage) is the real fix once an admin can create products.
- **Client-side guards and validation** (password length, stock warning) are convenience only: the services still
  validate everything, and the stock shown can be stale by the time you order (the flash-sale test of M5 is why).

## 9. What does not work yet

- **Duplicate `X-Correlation-Id` header:** both the gateway and the Order service add it to responses, so browsers see
  `id, id`. The client takes the first; the backend should set it once.
- **No refresh tokens or log-out on the server:** after 15 minutes you log in again; "Log out" only forgets the
  token in this tab, it does not revoke it.
- **New accounts have no wallet**, so every order from a fresh sign-up ends `CANCELLED / PAYMENT_FAILED` (M7 limit).
- **Timings only in the tab that placed the order**; reloading keeps them (same tab), another tab or device doesn't
  have them.
- Photos are stand-in stock photos (similar items, e.g. the mug has no Concord print), matched in the frontend; a
  new product gets an initial-letter plate.
- No admin screens (M9), no cancel-order button, no pagination beyond the API limits (50 orders,
  20–50 notifications).
- Only tested in one browser engine (the app's built-in Chromium) and with jsdom; no end-to-end browser test suite
  (Playwright) in CI.

## Topics to teach me from this milestone

1. How a SPA talks to a backend: fetch, JSON, CORS preflight, why `X-Correlation-Id` must be in `Expose-Headers`.
2. Where to keep a token in a browser: memory vs `sessionStorage` vs `localStorage` vs `httpOnly` cookie; XSS vs CSRF.
3. Decoding vs verifying a JWT; why the client never trusts its own decoding for security.
4. Polling with backoff vs long polling vs SSE vs WebSockets; `Retry-After` and back-pressure.
5. Showing eventually consistent state honestly: deriving UI from a final status, compensation in a saga.
6. React state and effects: cleanup, `AbortController`, race conditions when the user navigates away.
7. Money in JavaScript: floating point, minor units (paise), `Intl.NumberFormat`.
8. Accessibility basics: contrast ratios, focus management on route change, `aria-live`, reduced motion.
9. Testing UIs: Testing Library's "query by role" philosophy, faking `fetch`, what jsdom can't test.

Start with a 5-line summary of M8, then topic 1.
