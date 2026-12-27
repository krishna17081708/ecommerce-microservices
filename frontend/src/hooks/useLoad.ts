import { useCallback, useEffect, useState } from 'react';

/** Loads data once (and again on `reload()`), cancelling the request if the screen goes away. */
export interface Load<T> {
  data: T | null;
  error: Error | null;
  loading: boolean;
  /** When the last successful load finished (browser clock). */
  loadedAt: Date | null;
  reload: () => void;
}

export function useLoad<T>(fetcher: (signal: AbortSignal) => Promise<T>, deps: unknown[]): Load<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<Error | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadedAt, setLoadedAt] = useState<Date | null>(null);
  const [generation, setGeneration] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    fetcher(controller.signal).then(
      (value) => {
        setData(value);
        setLoadedAt(new Date());
        setError(null);
        setLoading(false);
      },
      (err: Error) => {
        if (controller.signal.aborted) return;
        setError(err);
        setLoading(false);
      },
    );
    return () => controller.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- the caller lists what the fetcher depends on
  }, [...deps, generation]);

  const reload = useCallback(() => setGeneration((g) => g + 1), []);
  return { data, error, loading, loadedAt, reload };
}
