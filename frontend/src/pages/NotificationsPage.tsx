import { Link } from 'react-router';
import { listMyNotifications } from '../api/concord';
import { useSession } from '../auth/AuthContext';
import { Problem } from '../components/Problem';
import { StepMark } from '../components/StepMark';
import { useLoad } from '../hooks/useLoad';

/** What the Notification service recorded for you: one message per settled order (never two, see M6). */
export function NotificationsPage() {
  const { token } = useSession();
  const notes = useLoad((signal) => listMyNotifications(token, 50, signal).then((r) => r.data), [token]);

  return (
    <div className="list-page">
      <div className="page-head">
        <h1 className="display">Notifications</h1>
        <p className="lede">
          One message per settled order, written by the Notification service when it reads the order’s final event.{' '}
          <button type="button" className="button button--link" onClick={notes.reload}>
            Refresh
          </button>
        </p>
      </div>
      {notes.error && <Problem error={notes.error} onRetry={notes.reload} />}
      {notes.loading && !notes.data && <p className="muted">Loading notifications…</p>}
      {notes.data && notes.data.length === 0 && <p className="empty">Nothing yet. A message appears here once one of your orders settles.</p>}
      {notes.data && notes.data.length > 0 && (
        <ol className="notes">
          {notes.data.map((n) => (
            <li key={n.id} className="note">
              <StepMark state={n.type === 'ORDER_CONFIRMED' ? 'done' : 'failed'} />
              <div className="note__body">
                <p className="note__message">{n.message}</p>
                <p className="note__meta">
                  <span className={n.type === 'ORDER_CONFIRMED' ? 'tone-ok' : 'tone-bad'}>{n.type === 'ORDER_CONFIRMED' ? 'Order confirmed' : 'Order cancelled'}</span>
                  {' · '}
                  <Link to={`/orders/${n.orderId}`}>
                    order <code>{n.orderId.slice(0, 8)}</code>
                  </Link>
                </p>
              </div>
              <time className="note__time num" dateTime={n.createdAt}>
                {new Date(n.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'medium' })}
              </time>
            </li>
          ))}
        </ol>
      )}
    </div>
  );
}
