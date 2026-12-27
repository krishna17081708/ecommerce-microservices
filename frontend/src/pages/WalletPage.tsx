import { Link } from 'react-router';
import { listMyOrders } from '../api/concord';
import type { Order } from '../api/types';
import { useSession } from '../auth/AuthContext';
import { useWallet } from '../auth/WalletContext';
import { Problem } from '../components/Problem';
import { formatMoney } from '../domain/money';
import { useLoad } from '../hooks/useLoad';

/** The balance the Payment service holds for you, and what your recent orders did to it. */
export function WalletPage() {
  const { token } = useSession();
  const { state, refresh } = useWallet();
  const orders = useLoad((signal) => listMyOrders(token, 10, signal).then((r) => r.data), [token]);

  return (
    <div className="wallet-page">
      <div className="page-head">
        <h1 className="display">Wallet</h1>
        <p className="lede">
          A simulated balance kept by the Payment service. Confirmed orders are charged; cancelled ones are not, or are
          refunded.{' '}
          <button type="button" className="button button--link" onClick={refresh}>
            Refresh
          </button>
        </p>
      </div>

      {state.status === 'loading' && <p className="muted">Loading balance…</p>}
      {state.status === 'error' && <Problem error={state.error} onRetry={refresh} />}
      {state.status === 'none' && (
        <div className="wallet-none">
          <p className="wallet__balance display">No wallet yet</p>
          <p>
            New accounts don’t get a wallet in this version (a <code>UserRegistered</code> event that opens one is planned),
            so every order from this account ends cancelled with “payment failed”. Log in as a demo customer to see a
            confirmed order.
          </p>
        </div>
      )}
      {state.status === 'ready' && (
        <div className="wallet">
          <p className="label">Balance</p>
          <p className="wallet__balance display num">{formatMoney(state.wallet.balance, state.wallet.currency)}</p>
          <p className="muted">
            Customer id <code>{state.wallet.customerId}</code>, taken by the gateway from your token, never from the page.
          </p>
        </div>
      )}

      <h2 className="label wallet__history-title">Recent orders and their effect</h2>
      {orders.data && orders.data.length === 0 && <p className="muted">No orders yet.</p>}
      {orders.data && orders.data.length > 0 && (
        <ul className="effects">
          {orders.data.map((o) => (
            <li key={o.orderId}>
              <Link to={`/orders/${o.orderId}`}>
                <code>{o.orderId.slice(0, 8)}</code>
              </Link>
              <span className="effects__what">{effect(o).text}</span>
              <span className={`effects__amount num ${effect(o).tone}`}>{effect(o).amount}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

function effect(o: Order): { text: string; amount: string; tone: string } {
  const amount = formatMoney(o.totalAmount, o.currency);
  if (o.status === 'CONFIRMED') return { text: 'Charged', amount: `− ${amount}`, tone: '' };
  if (o.status === 'PENDING') return { text: 'Deciding…', amount: '', tone: 'muted' };
  if (o.cancelReason === 'TIMEOUT') return { text: 'Cancelled (timed out): refunded if it was charged', amount: 'no change', tone: 'muted' };
  if (o.cancelReason === 'PAYMENT_FAILED') return { text: 'Charge failed', amount: 'no change', tone: 'muted' };
  return { text: 'Cancelled before payment', amount: 'no change', tone: 'muted' };
}
