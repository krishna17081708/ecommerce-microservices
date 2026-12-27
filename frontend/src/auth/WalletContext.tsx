import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { ApiError } from '../api/client';
import { getWallet } from '../api/concord';
import type { Wallet } from '../api/types';
import { useAuth } from './AuthContext';

/**
 * The logged-in customer's wallet, shown in the top bar and on the wallet page.
 *
 * Since M8.5 a new sign-up gets a wallet, but a moment AFTER sign-up: Auth publishes UserRegistered and
 * Payment opens the wallet when it reads that event (eventual consistency, usually well under a second).
 * So a 404 is first read as 'opening' and retried for a few seconds; only if it persists is it 'none'.
 * Screens call refresh() after an order settles, because the charge happens in another service.
 */
type WalletState =
  | { status: 'loading' }
  | { status: 'opening' }
  | { status: 'ready'; wallet: Wallet }
  | { status: 'none' }
  | { status: 'error'; error: Error };

/** How long a 404 counts as "being opened" before we believe there is no wallet. */
const WALLET_OPENING_WINDOW_MS = 10_000;
const WALLET_RETRY_MS = 500;

interface WalletValue {
  state: WalletState;
  refresh: () => void;
}

const WalletContext = createContext<WalletValue | null>(null);

export function WalletProvider({ children }: { children: ReactNode }) {
  const { session } = useAuth();
  const token = session?.token ?? null;
  const [state, setState] = useState<WalletState>({ status: 'loading' });
  const [generation, setGeneration] = useState(0);

  useEffect(() => {
    if (!token) return;
    const controller = new AbortController();
    const started = Date.now();
    let timer: number | undefined;
    const load = () => {
      getWallet(token, controller.signal).then(
        ({ data }) => setState({ status: 'ready', wallet: data }),
        (error: Error) => {
          if (controller.signal.aborted) return;
          if (error instanceof ApiError && error.status === 404) {
            if (Date.now() - started < WALLET_OPENING_WINDOW_MS) {
              setState({ status: 'opening' });
              timer = window.setTimeout(load, WALLET_RETRY_MS);
            } else {
              setState({ status: 'none' });
            }
          } else setState({ status: 'error', error });
        },
      );
    };
    load();
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [token, generation]);

  const refresh = useCallback(() => setGeneration((g) => g + 1), []);
  const value = useMemo(() => ({ state, refresh }), [state, refresh]);
  return <WalletContext.Provider value={value}>{children}</WalletContext.Provider>;
}

export function useWallet(): WalletValue {
  const value = useContext(WalletContext);
  if (!value) throw new Error('useWallet must be used inside <WalletProvider>');
  return value;
}
