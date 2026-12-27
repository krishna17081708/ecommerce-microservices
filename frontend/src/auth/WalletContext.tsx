import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { ApiError } from '../api/client';
import { getWallet } from '../api/concord';
import type { Wallet } from '../api/types';
import { useAuth } from './AuthContext';

/**
 * The logged-in customer's wallet, shown in the top bar and on the wallet page.
 * 'none' = GET /api/wallet answered 404: new sign-ups have no wallet yet (known M7 limitation).
 * Screens call refresh() after an order settles, because the charge happens in another service.
 */
type WalletState = { status: 'loading' } | { status: 'ready'; wallet: Wallet } | { status: 'none' } | { status: 'error'; error: Error };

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
    getWallet(token, controller.signal).then(
      ({ data }) => setState({ status: 'ready', wallet: data }),
      (error: Error) => {
        if (controller.signal.aborted) return;
        if (error instanceof ApiError && error.status === 404) setState({ status: 'none' });
        else setState({ status: 'error', error });
      },
    );
    return () => controller.abort();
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
