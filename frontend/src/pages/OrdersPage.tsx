import { useEffect } from 'react';
import { Link } from 'react-router';
import { listMyOrders } from '../api/concord';
import type { Order } from '../api/types';
import { useSession } from '../auth/AuthContext';
import { Problem } from '../components/Problem';
import { StatusWord } from '../components/StatusWord';
import { formatMoney } from '../domain/money';
import { getTimeline, wasSeen } from '../domain/timeline';
import { useLoad } from '../hooks/useLoad';

export function OrdersPage() {
  const { token } = useSession();
  const orders = useLoad((signal) => listMyOrders(token, 50, signal).then((r) => r.data), [token]);
  const anyPending = orders.data?.some((o) => o.status === 'PENDING') ?? false;
  const { reload } = orders;

  // While an order is still pending, re-read the list every 2 s so it settles in place.
  useEffect(() => {
    if (!anyPending) return;
    const t = window.setTimeout(reload, 2000);
    return () => window.clearTimeout(t);
  }, [anyPending, orders.data, reload]);

  return (
    <div className="list-page">
      <div className="page-head">
        <h1 className="display">My orders</h1>
        <p className="lede">Newest first, the last 50. An order that settled while you were elsewhere stays marked until you open it.</p>
      </div>
      {orders.error && <Problem error={orders.error} onRetry={orders.reload} />}
      {orders.loading && !orders.data && <p className="muted">Loading your orders…</p>}
      {orders.data && orders.data.length === 0 && (
        <div className="empty">
          <p>No orders yet.</p>
          <Link to="/" className="button button--primary">
            Open the catalogue
          </Link>
        </div>
      )}
      {orders.data && orders.data.length > 0 && (
        <table className="ledger">
          <caption className="visually-hidden">Your orders, newest first</caption>
          <thead>
            <tr>
              <th scope="col">Order</th>
              <th scope="col">Lines</th>
              <th scope="col" className="ledger__num">
                Total
              </th>
              <th scope="col">Status</th>
            </tr>
          </thead>
          <tbody>
            {orders.data.map((o) => (
              <OrderRow key={o.orderId} order={o} />
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}

function OrderRow({ order }: { order: Order }) {
  const fresh = order.status !== 'PENDING' && getTimeline(order.orderId).placedAt !== undefined && !wasSeen(order.orderId);
  const lines = order.items.map((l) => `${l.productName} × ${l.quantity}`).join(', ');
  return (
    <tr className={fresh ? 'ledger__row ledger__row--fresh' : 'ledger__row'}>
      <td>
        <Link to={`/orders/${order.orderId}`} className="ledger__link">
          <code>{order.orderId.slice(0, 8)}</code>
          <span className="visually-hidden"> (open order {order.orderId})</span>
        </Link>
        <span className="ledger__date">{new Date(order.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'short' })}</span>
      </td>
      <td className="ledger__lines">{lines}</td>
      <td className="ledger__num num">{formatMoney(order.totalAmount, order.currency)}</td>
      <td>
        <StatusWord status={order.status} reason={order.cancelReason} />
        {fresh && <span className="badge">New result</span>}
      </td>
    </tr>
  );
}
