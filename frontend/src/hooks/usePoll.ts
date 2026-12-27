import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';

/**
 * Polls a fetcher every `intervalMs` while the tab is visible, for the live admin screens.
 *
 * Unlike useLoad, a failed poll does not throw away the last good answer: the screen keeps showing it,
 * marked as stale, which is what you want while a crash is being demonstrated. The next poll starts only
 * after the previous one finished (no pile-up when the gateway is slow), and a 429 waits the gateway's
 * Retry-After. Cost: up to one interval of delay, and requests even when nothing changed.
 */
export interface Poll<T> {
  data: T | null;
  /** The last poll's error; cleared by the next successful poll. */
  error: Error | null;
  /** When the data shown was fetched (browser clock). */
  okAt: Date | null;
  /** Fetch now, then keep the normal rhythm. */
  refresh: () => void;
}

export function usePoll<T>(fetcher: (signal: AbortSignal) => Promise<T>, intervalMs: number, deps: unknown[]): Poll<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<Error | null>(null);
  const [okAt, setOkAt] = useState<Date | null>(null);
  const [kick, setKick] = useState(0);
  const fetcherRef = useRef(fetcher);
  useEffect(() => {
    fetcherRef.current = fetcher;
  }, [fetcher]);

  useEffect(() => {
    const controller = new AbortController();
    let timer: number | undefined;
    let running = false;

    const schedule = (ms: number) => {
      window.clearTimeout(timer);
      timer = window.setTimeout(tick, ms);
    };

    async function tick() {
      if (controller.signal.aborted || running) return;
      if (document.visibilityState === 'hidden') return; // resumed by the visibility listener
      running = true;
      let wait = intervalMs;
      try {
        const value = await fetcherRef.current(controller.signal);
        if (controller.signal.aborted) return;
        setData(value);
        setError(null);
        setOkAt(new Date());
      } catch (err) {
        if (controller.signal.aborted) return;
        setError(err as Error);
        if (err instanceof ApiError && err.status === 429 && err.retryAfterSeconds) {
          wait = Math.max(intervalMs, err.retryAfterSeconds * 1000);
        }
      } finally {
        running = false;
      }
      if (!controller.signal.aborted) schedule(wait);
    }

    const onVisible = () => {
      if (document.visibilityState === 'visible') schedule(0);
    };
    document.addEventListener('visibilitychange', onVisible);
    schedule(0);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', onVisible);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- the caller lists what the fetcher depends on
  }, [...deps, intervalMs, kick]);

  const refresh = useCallback(() => setKick((k) => k + 1), []);
  return { data, error, okAt, refresh };
}
