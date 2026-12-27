# Product

<!-- impeccable:product-schema 1 -->

> Written by Claude from the M8 task brief (no live interview was run in this session). Lines marked
> *(inferred)* are Claude's reading of the brief, not something the project owner confirmed.

## Platform

web

## Stack

delegated: React 19 + TypeScript + Vite 8, React Router for the screens, Vitest + Testing Library for tests. Chosen
because the roadmap suggested it, the gateway's CORS already allows the Vite dev origin (`http://localhost:5173`), and
it is the most common stack a backend interviewer will recognise.

## Users

- **The student who built Concord**, running it locally to demo it in interviews and to learn from it. They log in as
  the demo customers (alice has money, bob little, broke none) and place orders to show what the backend does.
- **The person watching the demo** (an interviewer or reviewer for a backend role) *(inferred)*: technical, short on
  time, and interested in what happens behind the button: services, events, failures, consistency, not in shopping.
- Inside the fiction, a **customer** of a small shop who buys a few items and wants to know whether the order went
  through, what it cost, and why it failed if it did.

## Product Purpose

Concord is an event-driven order system: an order is accepted immediately as `PENDING`, then travels through
Inventory (reserve stock), Payment (charge a simulated wallet) and back to Order, which ends it `CONFIRMED` or
`CANCELLED` (out of stock, payment failed, timeout, or cancelled by the customer while pending, since M8.5), after which Notification records a message. The frontend
gives that system a face: log in, browse products with live stock, place an order, watch it settle, then see the
wallet and notifications change. Success: a full purchase, including a cancelled one, works from the browser against
the real backend, and a viewer understands within seconds that the order is being decided asynchronously by several
services.

## Positioning

The product is not the shop; it is the order's journey. A normal store hides the asynchronous part behind a spinner
or an instant "thank you". Concord shows it: the order exists before it is decided, and the status page is where the
saga becomes visible (each step and its outcome).

## Operating Context

- Run locally: `docker compose up -d`, six Spring Boot services, the Vite dev server on port 5173, all API traffic
  through the gateway at `http://localhost:8080`.
- Demoed on a laptop screen, often shared over a video call or projected *(inferred)*; also checked on a phone width.
- Used next to terminal windows with service logs. The correlation id is not shown in the customer screens (decided
  27 Dec 2026: a customer has no use for it); log tracing belongs to the admin screens (M9).

## Capabilities and Constraints

- Screens: sign up / log in, products with stock, place order, order status (PENDING → final, polling), my orders,
  wallet balance, my notifications.
- API: `POST /api/auth/signup|login`; public `GET /api/products`; with a Bearer token `POST/GET /api/orders`,
  `GET /api/orders?limit=`, `GET /api/wallet`, `GET /api/notifications?limit=`. Errors are RFC 9457 ProblemDetail
  JSON; 401 (token missing/expired), 429 with `Retry-After`, 503 when Inventory is down while ordering.
- Tokens last 15 minutes; no refresh token and no log-out endpoint (log-out = forget the token on the client).
- The order API reports only the status and cancel reason, not each saga step. The UI may only claim what the API
  can show: a step is drawn as done only when the final state proves it (e.g. CONFIRMED proves stock was reserved and
  payment succeeded; `PAYMENT_FAILED` proves stock was reserved and then released).
- New sign-ups get their wallet a moment after sign-up (M8.5, eventual consistency): the UI says "Opening wallet…"
  and holds Place order until it exists.
- Money is INR with two decimals; there are five demo products; quantities 1–100, at most 50 lines per order.

## Brand Commitments

- Name: **Concord**. No logo or brand assets exist.
- The project owner asked that it must not look like an average e-commerce site (no generic product grid with blue
  buttons).

## Evidence on Hand

- Real demo data from the seed: Blue T-shirt ₹999 (50), Black Cap ₹499 (30), Concord Coffee Mug ₹349 (100), Grey
  Hoodie ₹1,999 (10), Flash-sale Sneakers ₹2,499 (5).
- Demo users alice / bob / broke @concord.test. No photos of products, no testimonials, no metrics to show in the UI.

## Product Principles

1. The order's journey is the hero; the catalogue is just the way in.
2. Never claim more than the backend proved: show what is known, say what is still pending.
3. Failure is a first-class outcome: a cancelled order is explained as clearly as a confirmed one.
4. The order id is visible and copyable; each product has a photo.

## Accessibility & Inclusion

WCAG 2.2 AA as the target *(inferred)*: contrast, full keyboard use, visible focus, status changes announced to
screen readers, and reduced motion respected.
