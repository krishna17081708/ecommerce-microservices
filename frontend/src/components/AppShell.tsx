import { NavLink, Outlet, useLocation, useNavigate } from 'react-router';
import { useEffect, useRef } from 'react';
import { useAuth, useSession } from '../auth/AuthContext';
import { useWallet } from '../auth/WalletContext';
import { formatMoney } from '../domain/money';

/** Hairline top bar: wordmark, the four places, wallet, who is logged in. */
export function AppShell() {
  const session = useSession();
  const { signOut } = useAuth();
  const { state } = useWallet();
  const navigate = useNavigate();
  const location = useLocation();
  const mainRef = useRef<HTMLElement>(null);

  // On navigation, move focus to the new page's content so keyboard and screen-reader users
  // land on it instead of staying on the link they clicked.
  const first = useRef(true);
  useEffect(() => {
    window.scrollTo(0, 0);
    if (first.current) {
      first.current = false;
      return;
    }
    mainRef.current?.focus({ preventScroll: true });
  }, [location.pathname]);

  let walletText: string;
  if (state.status === 'ready') walletText = formatMoney(state.wallet.balance, state.wallet.currency);
  else if (state.status === 'opening') walletText = 'Opening wallet…';
  else if (state.status === 'none') walletText = 'No wallet';
  else if (state.status === 'error') walletText = 'Unavailable';
  else walletText = '…';

  return (
    <div className="shell">
      <a className="skip-link" href="#main">
        Skip to content
      </a>
      <header className="topbar">
        <NavLink to="/" className="wordmark" aria-label="Concord, catalogue">
          Concord
        </NavLink>
        <nav className="topnav" aria-label="Main">
          <NavLink to="/" end>
            Catalogue
          </NavLink>
          <NavLink to="/orders">My orders</NavLink>
          <NavLink to="/notifications">Notifications</NavLink>
          <NavLink to="/wallet">Wallet</NavLink>
        </nav>
        <div className="topbar__account">
          <NavLink to="/wallet" className="topbar__wallet" aria-label={`Wallet balance: ${walletText}`}>
            <span className="topbar__wallet-label">Wallet</span> <strong>{walletText}</strong>
          </NavLink>
          <span className="topbar__email" title={session.email}>
            {session.email}
          </span>
          <button
            type="button"
            className="button button--link"
            onClick={() => {
              signOut('signed-out');
              navigate('/login');
            }}
          >
            Log out
          </button>
        </div>
      </header>
      <main id="main" ref={mainRef} tabIndex={-1} className="page">
        <Outlet />
      </main>
    </div>
  );
}
