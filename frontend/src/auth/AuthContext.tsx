import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { setUnauthorizedListener } from '../api/client';
import { isExpired, readClaims, type TokenClaims } from './jwt';

/**
 * Who is logged in. The access token lives in sessionStorage:
 * - survives a page reload (handy while demoing), disappears when the tab closes;
 * - readable by any script on the page, like localStorage, so an XSS bug could steal it. An
 *   httpOnly cookie would hide it from scripts but needs backend changes (cookie + CSRF protection);
 *   with a 15-minute token and no refresh token this is the accepted trade-off for M8.
 * Log-out only forgets the token: there is no revocation endpoint, so a copied token keeps working
 * until it expires.
 */
export type SignOutReason = 'expired' | 'signed-out';

interface Session {
  token: string;
  email: string;
  claims: TokenClaims;
}

interface AuthValue {
  session: Session | null;
  lastSignOutReason: SignOutReason | null;
  signIn: (token: string, email: string) => void;
  signOut: (reason?: SignOutReason) => void;
}

const STORAGE_KEY = 'concord.session';
const AuthContext = createContext<AuthValue | null>(null);

function loadSession(): Session | null {
  try {
    const raw = sessionStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    const { token, email } = JSON.parse(raw) as { token: string; email: string };
    const claims = readClaims(token);
    if (!claims || isExpired(claims)) return null;
    return { token, email, claims };
  } catch {
    return null;
  }
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session | null>(loadSession);
  const [lastSignOutReason, setLastSignOutReason] = useState<SignOutReason | null>(null);

  const signOut = useCallback((reason: SignOutReason = 'signed-out') => {
    sessionStorage.removeItem(STORAGE_KEY);
    // Per-tab order timings belong to the user who placed those orders.
    sessionStorage.removeItem('concord.timelines');
    sessionStorage.removeItem('concord.seenFinal');
    setSession(null);
    setLastSignOutReason(reason);
  }, []);

  const signIn = useCallback((token: string, email: string) => {
    const claims = readClaims(token);
    if (!claims) throw new Error('The log-in response did not contain a readable token.');
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ token, email }));
    setSession({ token, email, claims });
    setLastSignOutReason(null);
  }, []);

  // Any 401 on a request that carried our token means it expired (or the auth service restarted
  // with a new key): drop it and go back to log in.
  useEffect(() => {
    setUnauthorizedListener(() => signOut('expired'));
    return () => setUnauthorizedListener(null);
  }, [signOut]);

  // Drop the token the moment it expires instead of waiting for the next failed call.
  useEffect(() => {
    if (!session) return;
    const msLeft = session.claims.exp * 1000 - Date.now();
    const timer = window.setTimeout(() => signOut('expired'), Math.max(0, msLeft));
    return () => window.clearTimeout(timer);
  }, [session, signOut]);

  const value = useMemo(
    () => ({ session, lastSignOutReason, signIn, signOut }),
    [session, lastSignOutReason, signIn, signOut],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthValue {
  const value = useContext(AuthContext);
  if (!value) throw new Error('useAuth must be used inside <AuthProvider>');
  return value;
}

/** For screens that only render when logged in (RequireAuth guarantees it). */
export function useSession(): Session {
  const { session } = useAuth();
  if (!session) throw new Error('useSession used without a session');
  return session;
}
