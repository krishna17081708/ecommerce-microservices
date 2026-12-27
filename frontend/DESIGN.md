# Concord — design system ("Watchmaker's catalogue")

Source of truth for the frontend's look. Tokens live in `src/styles/tokens.css`; this file says what they are for.
Product context is in `PRODUCT.md`; the direction contract is in `.impeccable/surfaces/src-app-tsx.md`.

## Idea

A printed watchmaker's catalogue: porcelain paper, ink, one-pixel seams, and one precise instrument — a chronograph
that times each order from Place order to its outcome. Restraint is the identity: no cards, no shadows, no gradients,
no decorative colour.

## Colour

| Token | Value | Use | Contrast on paper |
|---|---|---|---|
| `--paper` | #f4f4f1 | page ground | — |
| `--ink` | #111214 | text, strong rules | 17.0:1 |
| `--ink-2` | #3c3f45 | secondary text | 9.6:1 |
| `--ink-3` | #5a5d63 | labels, meta | 6.0:1 |
| `--seam` | #d6d6d0 | hairlines between rows | — |
| `--steel` | #1f4fa3 | **only** actions and running time (links, primary button, the hand, a running readout) | 7.0:1 (white on steel 7.8:1) |
| `--ok` | #1e6b47 | confirmed outcome | 5.9:1 |
| `--bad` | #b3261e | cancelled outcome, low stock, errors | 5.9:1 |

Green and red never decorate; they mean an outcome. Every state carried by colour is also carried by a shape or a word.

## Type

- **Bodoni Moda** (display, self-hosted variable woff2, latin + latin-ext for ₹): wordmark, page titles, product
  names, totals, the status word, the dial readout.
- **Hanken Grotesk** (UI, self-hosted): everything else, including ids and emails (`--font-data`), with tabular
  figures so numbers line up.
- Ramp: status (≤ 6rem) > display > totals > names > body 1.0625rem > small > label (0.8125rem, 600, +0.1em, caps).

## Structure

- Hairline top bar: wordmark, nav, wallet, account. Content splits into a main column and a side column divided by a
  one-pixel ink rule; below 960px they stack.
- Lists are rows separated by `--seam` hairlines; sections are separated by `--ink` rules. No boxes around content.
- Focus: 2px steel outline with offset on every interactive element; a skip link; route changes focus `<main>`.

## Signature: the chronograph (`src/components/Chronograph.tsx`)

- 60-tick hairline track, ink rim, blued-steel seconds hand with a counterweight.
- Sweeps while the order is `PENDING`; stops at the moment this tab first saw the final status.
- Marks sit outside the hand's reach at observed times: ink = accepted, green/red = settled.
- Full size in the order page's side column; `compact` beside the status word below 960px and in the catalogue
  slip's "Your last order" (only when this tab timed that order — no made-up dials).
- Reduced motion: the hand doesn't sweep; the numeric readout still updates.

## Product photo plates (`src/components/ProductPhoto.tsx`)

- A 4:5 photo in a hairline frame (`--seam` outline) on `--paper-sunk`: 5.5rem in catalogue rows (4.5rem on
  phones), 2.5rem thumbnails in order lines. Decorative (`alt=""`) because the name always sits beside it.
- Each photo has its own crop (`object-position`) and optional zoom in `src/domain/productPhotos.ts`, so the product
  stays inside the frame. Choose light, plain, unbranded shots that sit on the porcelain ground.
- No photo → the plate shows the name's initial in Bodoni, never a broken image.

## Step marks (`src/components/StepMark.tsx`)

filled = done · hollow = waiting · struck = failed · half = compensated · dash = skipped · dotted = unknown, each with
a visually hidden state name.

## Operations screens (M9, `src/pages/Admin*.tsx`, `src/styles/ops.css`)

- Same world, read as a register of the running system, built for a projected screen (nothing below
  `--size-small`). Main column (orders, latest orders) and side column (stock, counts, dead letters, event log) split
  by an ink rule; the consistency report runs full width below.
- Services as a strip of hairline cells, in the order a request meets them; a down service gets `--bad-wash` and a
  struck mark.
- Stuck orders are the one framed block: a full `--bad` border on `--bad-wash`, never a bar down one side.
- Rule and handler states reuse the step marks: OK = filled, broken = struck, can't tell = dotted, not yet = hollow.
- Order counts use the display face at `--size-total` in a three-cell register, not a hero metric.
- A failed refresh keeps the last data and says so in red under the title; a missing part says which service didn't
  answer while the rest of the page keeps working.

## Motion

One authored moment: the status word sets in when the order settles (fade/blur, exponential ease-out); waiting step
marks breathe. Both are removed under `prefers-reduced-motion`.

## Don't

Cards, shadows, gradients, a second accent colour, emoji or glyph icons (icons are authored SVG in `Icon.tsx`),
eyebrow labels above headings, an installed system font as a visible face.
