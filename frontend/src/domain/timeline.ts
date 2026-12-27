/**
 * What THIS browser saw happen to an order, kept per order id in sessionStorage.
 * Times are the browser's clock (Date.now()), never mixed with the server's `createdAt`,
 * so the stopwatch is not skewed by a difference between the two clocks.
 *
 * - placedAt:    just before POST /api/orders was sent
 * - acceptedAt:  when the 201 (PENDING) came back
 * - settledAt:   the first poll that returned CONFIRMED/CANCELLED. Polling runs every 0.5 s at first,
 *                so this is up to one poll interval after the order really settled.
 */
export interface Timeline {
  placedAt?: number;
  acceptedAt?: number;
  settledAt?: number;
}

const KEY = 'concord.timelines';
const MAX_ENTRIES = 50;

function readAll(): Record<string, Timeline> {
  try {
    return JSON.parse(sessionStorage.getItem(KEY) ?? '{}') as Record<string, Timeline>;
  } catch {
    return {};
  }
}

export function getTimeline(orderId: string): Timeline {
  return readAll()[orderId] ?? {};
}

export function updateTimeline(orderId: string, patch: Partial<Timeline>): Timeline {
  const all = readAll();
  const next = { ...all[orderId], ...patch };
  all[orderId] = next;
  const ids = Object.keys(all);
  for (const old of ids.slice(0, Math.max(0, ids.length - MAX_ENTRIES))) delete all[old];
  sessionStorage.setItem(KEY, JSON.stringify(all));
  return next;
}

/** Orders that changed state while the user was elsewhere stay highlighted in My orders until opened. */
const SEEN_KEY = 'concord.seenFinal';

export function markSeen(orderId: string): void {
  const seen = new Set<string>(JSON.parse(sessionStorage.getItem(SEEN_KEY) ?? '[]') as string[]);
  seen.add(orderId);
  sessionStorage.setItem(SEEN_KEY, JSON.stringify([...seen].slice(-200)));
}

export function wasSeen(orderId: string): boolean {
  return (JSON.parse(sessionStorage.getItem(SEEN_KEY) ?? '[]') as string[]).includes(orderId);
}
