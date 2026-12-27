import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { getOrder, listMyNotifications } from '../api/concord';
import type { Notification, Order } from '../api/types';
import { isFinal, type NotificationEvidence } from '../domain/saga';
import { getTimeline, updateTimeline, type Timeline } from '../domain/timeline';

/**
 * Polls GET /api/orders/{id} until the order is CONFIRMED or CANCELLED, then polls
 * GET /api/notifications until this order's notification shows up.
 *
 * Why polling and not Server-Sent Events: the order settles in about a second, the API already has
 * GET /orders/{id}, and polling needs no new backend code, no long-lived connections through the
 * gateway, and survives a gateway restart. Cost: up to one interval of delay and some wasted
 * requests. The interval grows (0.5 s → 1 s → 2 s) so a stuck order does not hammer the gateway
 * (its rate limit is 40 requests burst, 20/s per user). A 429 waits the server's Retry-After.
 */
export interface OrderWatch {
  order: Order | null;
  timeline: Timeline;
  evidence: NotificationEvidence;
  error: ApiError | Error | null;
  /** The last poll failed but we keep trying (network blip, 429, 503). */
  retrying: boolean;
}

export interface OrderWatchControls extends OrderWatch {
  /**
   * Show an order the page got from another call (the cancel response) at once, instead of waiting for
   * the next poll. Polling keeps running and records the settle time, the wallet refresh and the
   * notification exactly as for any other final status.
   */
  applyOrder: (order: Order) => void;
}

const NOTIFICATION_ATTEMPTS = 15;

export function pollDelayMs(sinceStartMs: number): number {
  if (sinceStartMs < 10_000) return 500;
  if (sinceStartMs < 60_000) return 1000;
  return 2000;
}

export function useOrderWatch(token: string, orderId: string, onSettled?: (order: Order) => void): OrderWatchControls {
  const [state, setState] = useState<OrderWatch>(() => ({
    order: null,
    timeline: getTimeline(orderId),
    evidence: { found: null, gaveUp: false },
    error: null,
    retrying: false,
  }));
  const onSettledRef = useRef(onSettled);
  useEffect(() => {
    onSettledRef.current = onSettled;
  }, [onSettled]);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const started = Date.now();
    let timer: number | undefined;
    let stopped = false;

    const later = (fn: () => void, ms: number) => {
      if (!stopped) timer = window.setTimeout(fn, ms);
    };

    const pollOrder = async () => {
      try {
        const { data: order } = await getOrder(token, orderId, signal);
        let timeline = getTimeline(orderId);
        if (isFinal(order) && timeline.placedAt && !timeline.settledAt) {
          timeline = updateTimeline(orderId, { settledAt: Date.now() });
        }
        setState((s) => ({ ...s, order, timeline, error: null, retrying: false }));
        if (isFinal(order)) {
          onSettledRef.current?.(order);
          void pollNotification(order, 1);
        } else {
          later(pollOrder, pollDelayMs(Date.now() - started));
        }
      } catch (error) {
        if (signal.aborted) return;
        const err = error as Error;
        const transient = !(err instanceof ApiError) || err.status === 429 || err.status >= 500;
        setState((s) => ({ ...s, error: err, retrying: transient }));
        if (transient) {
          const wait = err instanceof ApiError && err.retryAfterSeconds ? err.retryAfterSeconds * 1000 : 2000;
          later(pollOrder, wait);
        }
      }
    };

    const pollNotification = async (order: Order, attempt: number) => {
      let found: Notification | undefined;
      try {
        const { data } = await listMyNotifications(token, 20, signal);
        found = data.find((n) => n.orderId === order.orderId);
      } catch {
        if (signal.aborted) return; // otherwise: treat as "not found yet" and try again
      }
      const gaveUp = !found && attempt >= NOTIFICATION_ATTEMPTS;
      setState((s) => ({ ...s, evidence: { found: found ?? null, gaveUp } }));
      if (!found && !gaveUp) later(() => void pollNotification(order, attempt + 1), 1000);
    };

    void pollOrder();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [token, orderId]);

  const applyOrder = useCallback(
    (order: Order) => {
      if (order.orderId !== orderId) return;
      // Record the settle time now, as pollOrder would: otherwise the dial would stop at the placing time (0.0 s).
      let timeline = getTimeline(orderId);
      if (isFinal(order) && timeline.placedAt && !timeline.settledAt) {
        timeline = updateTimeline(orderId, { settledAt: Date.now() });
      }
      setState((s) => ({ ...s, order, timeline, error: null, retrying: false }));
    },
    [orderId],
  );

  return { ...state, applyOrder };
}
