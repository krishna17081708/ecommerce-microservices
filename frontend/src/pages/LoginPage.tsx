import { useState, type FormEvent } from 'react';
import { Navigate, useLocation, useNavigate } from 'react-router';
import { API_BASE_URL } from '../api/client';
import { logIn, signUp } from '../api/concord';
import { useAuth } from '../auth/AuthContext';
import { Problem } from '../components/Problem';

type Mode = 'login' | 'signup';

// The demo users seeded by the auth service (docs/design.md §13). Their password is public demo data.
const DEMO_PASSWORD = 'concord-demo-123';
const DEMO_USERS = [
  { email: 'alice@concord.test', note: 'plenty of money: orders confirm' },
  { email: 'bob@concord.test', note: 'a little money: bigger orders fail' },
  { email: 'broke@concord.test', note: 'empty wallet: every order is cancelled' },
  { email: 'admin@concord.test', note: 'operations dashboard: every service, live' },
];

export function LoginPage() {
  const { session, signIn, lastSignOutReason } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  // Return to the page that needed a log-in (e.g. after the token expired), but not after a deliberate
  // log-out: the next person to log in should not land on the previous user's order.
  // Decided once, when the page opens: signIn() clears lastSignOutReason before we navigate.
  const [from] = useState(() =>
    lastSignOutReason === 'signed-out' ? '/' : ((location.state as { from?: string } | null)?.from ?? '/'),
  );

  const [mode, setMode] = useState<Mode>('login');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<Error | null>(null);
  const [created, setCreated] = useState(false);

  if (session) return <Navigate to={from} replace />;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      if (mode === 'signup') {
        await signUp(email, password);
        setCreated(true);
      }
      const { data } = await logIn(email, password);
      signIn(data.accessToken, email.trim().toLowerCase());
      navigate(from, { replace: true });
    } catch (err) {
      setError(err as Error);
    } finally {
      setBusy(false);
    }
  };

  const passwordTooShort = mode === 'signup' && password.length > 0 && password.length < 8;

  return (
    <div className="login">
      <section className="login__intro">
        <p className="wordmark wordmark--large">Concord</p>
        <div>
          <h1 className="login__headline">Place an order. Watch four services settle it.</h1>
          <p className="login__lede">
            Your order is accepted at once as pending. Inventory reserves the stock, Payment charges the wallet, and the
            order ends confirmed or cancelled, timed to the tenth of a second.
          </p>
        </div>
        <dl className="login__facts">
          <div>
            <dt>Token</dt>
            <dd>15 minutes, then log in again</dd>
          </div>
          <div>
            <dt>Gateway</dt>
            <dd>every request goes through {new URL(API_BASE_URL).host}</dd>
          </div>
        </dl>
      </section>

      <section className="login__panel" aria-labelledby="login-title">
        <div className="segmented" role="group" aria-label="Account">
          <button type="button" aria-pressed={mode === 'login'} onClick={() => { setMode('login'); setError(null); }}>
            I have an account
          </button>
          <button type="button" aria-pressed={mode === 'signup'} onClick={() => { setMode('signup'); setError(null); }}>
            I’m new here
          </button>
        </div>
        <h2 id="login-title" className="visually-hidden">
          {mode === 'login' ? 'Log in' : 'Create account'}
        </h2>

        {lastSignOutReason === 'expired' && !error && (
          <p className="notice" role="status">
            Your session ended (tokens last 15 minutes). Log in again to continue.
          </p>
        )}

        <form className="form" onSubmit={submit}>
          <div className="field">
            <label htmlFor="email">Email</label>
            <input id="email" type="email" autoComplete="email" required maxLength={254} value={email} onChange={(e) => setEmail(e.target.value)} />
          </div>
          <div className="field">
            <label htmlFor="password">Password</label>
            <input
              id="password"
              type="password"
              autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
              required
              minLength={mode === 'signup' ? 8 : undefined}
              maxLength={72}
              aria-describedby={mode === 'signup' ? 'password-hint' : undefined}
              aria-invalid={passwordTooShort || undefined}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
            />
            {mode === 'signup' && (
              <p id="password-hint" className={`field__hint${passwordTooShort ? ' field__hint--bad' : ''}`}>
                8 to 72 characters.
              </p>
            )}
          </div>
          {mode === 'signup' && (
            <p className="field__hint">New accounts start with a ₹5,000 demo wallet (simulated money). The Payment service opens it a moment after sign-up.</p>
          )}
          {error && <Problem error={error} context="auth" />}
          {created && error && <p className="field__hint">The account was created; try logging in.</p>}
          <button type="submit" className="button button--primary button--wide" disabled={busy}>
            {busy ? (mode === 'login' ? 'Logging in…' : 'Creating account…') : mode === 'login' ? 'Log in' : 'Create account and log in'}
          </button>
        </form>

        {mode === 'login' && (
          <div className="demo-users">
            <p className="demo-users__title">Demo accounts</p>
            <ul>
              {DEMO_USERS.map((u) => (
                <li key={u.email}>
                  <button
                    type="button"
                    className="demo-users__fill"
                    onClick={() => {
                      setEmail(u.email);
                      setPassword(DEMO_PASSWORD);
                      setError(null);
                    }}
                  >
                    <span className="demo-users__email">{u.email}</span>
                    <span className="demo-users__note">{u.note}</span>
                  </button>
                </li>
              ))}
            </ul>
            <p className="field__hint">Fills the form with the shared demo password; you still press Log in.</p>
          </div>
        )}
      </section>
    </div>
  );
}
