import { NavLink, Outlet, useLocation, useNavigate } from 'react-router';
import { useEffect, useRef } from 'react';
import { useAuth, useSession } from '../auth/AuthContext';

/** The operations bar: same hairline top bar as the shop, without wallet and shop navigation. */
export function AdminShell() {
  const session = useSession();
  const { signOut } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const mainRef = useRef<HTMLElement>(null);

  const first = useRef(true);
  useEffect(() => {
    window.scrollTo(0, 0);
    if (first.current) {
      first.current = false;
      return;
    }
    mainRef.current?.focus({ preventScroll: true });
  }, [location.pathname]);

  return (
    <div className="shell">
      <a className="skip-link" href="#main">
        Skip to content
      </a>
      <header className="topbar">
        <NavLink to="/admin" className="wordmark" aria-label="Concord operations">
          Concord
        </NavLink>
        <nav className="topnav" aria-label="Operations">
          <NavLink to="/admin">
            Operations
          </NavLink>
        </nav>
        <div className="topbar__account">
          <span className="topbar__role">Admin</span>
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
