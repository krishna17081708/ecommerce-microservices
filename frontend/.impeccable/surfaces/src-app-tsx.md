---
version: 1
slug: "src-app-tsx"
primary_target: "src/App.tsx"
related_targets: []
---

# Concord customer screens

- **Scope:** all M8 customer screens: sign up / log in, catalogue (products with live stock + order slip), order page (PENDING → final, polling), my orders, wallet, notifications. Production-ready React screens.
- **Mode:** Operate.
- **Audience/job:** the student demoing Concord to a backend interviewer; the viewer must see within seconds that the order is decided asynchronously by several services.
- **Proof:** real seed data only (five products, three demo users); timings are what the page itself observed while polling, labelled as such.
- **Constraints:** never claim a step the API did not prove; ids copyable; WCAG 2.2 AA; reduced motion; works at 375 px; not gimmicky (user answer).

## Direction contract

THESIS: A fine watch catalogue for an order system: precise, quiet, timed. The order is a stopwatch that runs while services decide and stops when it settles. Refuses the product-grid shop with blue CTA cards.

OWN-WORLD: Porcelain-white ground (#f4f4f1), ink #111214, one neutral ramp, one-pixel seams instead of cards or shadows, blued-steel #1f4fa3 only where you can act or where time is running, green #1e6b47 confirmed, red #b3261e cancelled/low stock. Bodoni Moda for names, headlines and totals; Hanken Grotesk for UI; tabular figures everywhere; spaced small-caps reference numbers (REF. CPB-02).

STORY: The visitor logs in, picks quantities from the catalogue, places the order, watches the stopwatch run on the order page while each step is marked as the backend proves it, sees it stop at Confirmed or Cancelled with the reason, then sees wallet and notifications change.

FIRST VIEWPORT: Catalogue: hairline top bar (Concord serif wordmark, nav, wallet). Left: serif headline + one-line lede, then five full-width rows (ref, serif name, price, units in reserve, quantity stepper). Right column 400px: order slip with lines, large serif total, single blued-steel Place order button; under it the last order's dial and outcome.

FORM: Watchmaker's catalogue, position 6 of 7 in the grounded list (reroll round 2), seed:a6043995c1844e52.

FINISH: "unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance"

Signature move: the order page's chronograph — a hairline 60-tick minute track with a blued-steel hand sweeping elapsed seconds while PENDING, step marks placed at the times this page observed them, the hand stopping and the status word set when the order settles (reduced motion: no sweep, numeric elapsed only).
