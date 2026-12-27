import { useCallback, useEffect, useState } from 'react';
import { Link, useParams } from 'react-router';
import { ApiError } from '../api/client';
import { cancelOrder } from '../api/concord';
import type { Order } from '../api/types';
import { useSession } from '../auth/AuthContext';
import { useWallet } from '../auth/WalletContext';
import { Chronograph, type ChronoMark } from '../components/Chronograph';
import { CopyId } from '../components/CopyId';
import { Problem } from '../components/Problem';
import { ProductPhoto } from '../components/ProductPhoto';
import { StatusWord } from '../components/StatusWord';
import { useMediaQuery } from '../hooks/useMediaQuery';
import { StepMark } from '../components/StepMark';
import { formatMoney } from '../domain/money';
import { deriveSteps, reasonText, summarize } from '../domain/saga';
import { formatElapsed } from '../domain/time';
import { markSeen } from '../domain/timeline';
import { useOrderWatch } from '../hooks/useOrderWatch';

export function OrderPage() {
  const { orderId = '' } = useParams();
  const { token } = useSession();
  const wallet = useWallet();
  const refreshWallet = wallet.refresh;

  // When the order settles, the wallet may have changed in another service: re-read it.
  const onSettled = useCallback(() => refreshWallet(), [refreshWallet]);
  const watch = useOrderWatch(token, orderId, onSettled);
  const narrow = useMediaQuery('(max-width: 960px)');
  const { order, timeline, evidence, error, retrying, applyOrder } = watch;

  useEffect(() => {
    if (order && order.status !== 'PENDING') markSeen(order.orderId);
  }, [order]);

  if (!order) {
    if (error && !retrying) {
      const notFound = error instanceof ApiError && error.status === 404;
      return (
        <div className="order order--missing">
          <h1 className="display">{notFound ? 'No such order' : 'This order could not be loaded'}</h1>
          <Problem error={error} />
          <Link to="/orders" className="button button--quiet">
            See my orders
          </Link>
        </div>
      );
    }
    return (
      <div className="order" aria-busy="true">
        <p className="label">Order no.</p>
        <p className="muted">Loading order {orderId}…</p>
        {error && <Problem error={error} />}
      </div>
    );
  }

  const walletForSummary = wallet.state.status === 'none' ? 'none' : wallet.state.status === 'ready' ? wallet.state.wallet : null;
  const steps = deriveSteps(order, evidence);
  const final = order.status !== 'PENDING';
  const placedHere = timeline.placedAt !== undefined;
  const settledFor = (t: number | undefined) => (t !== undefined && timeline.placedAt !== undefined ? t - timeline.placedAt : undefined);
  const acceptedMs = settledFor(timeline.acceptedAt);
  const settledMs = settledFor(timeline.settledAt);

  const marks: ChronoMark[] = [];
  if (acceptedMs !== undefined) marks.push({ atMs: acceptedMs, label: 'accepted', tone: 'ink' });
  if (settledMs !== undefined) marks.push({ atMs: settledMs, label: 'settled', tone: order.status === 'CONFIRMED' ? 'ok' : 'bad' });

  const stepTime: Record<string, number | undefined> = { accepted: acceptedMs, outcome: settledMs };
  const chrono = placedHere ? (
    <Chronograph
      startMs={timeline.placedAt!}
      stopMs={final ? (timeline.settledAt ?? timeline.placedAt!) : null}
      marks={marks}
      label={final ? (order.status === 'CONFIRMED' ? 'Confirmed in' : 'Cancelled in') : 'Waiting for the services'}
      compact={narrow}
    />
  ) : null;

  return (
    <div className="order">
      <section className="order__main" aria-labelledby="order-status">
        <Link to="/orders" className="back-link">
          My orders
        </Link>
        <p className="label">Order no.</p>
        <CopyId value={order.orderId} label="order id" />

        <div className="order__status" aria-live="polite">
          <h1 id="order-status" className="order__status-word">
            <span className="visually-hidden">Order status:</span>{' '}
            <StatusWord status={order.status} reason={order.cancelReason} size="large" />
          </h1>
          {order.cancelReason && <p className="order__reason">{reasonText(order.cancelReason)}</p>}
          <p className="order__summary">{summarize(order, walletForSummary)}</p>
          {narrow && chrono}
          {!final && <CancelControl token={token} orderId={order.orderId} onCancelled={applyOrder} />}
          {!narrow && placedHere && final && settledMs !== undefined && (
            <p className="order__timing num">
              Settled {formatElapsed(settledMs)} after you pressed Place order.
            </p>
          )}
        </div>

        {retrying && error && (
          <p className="notice" role="status">
            Lost contact with the gateway; still trying. ({error.message})
          </p>
        )}

        <h2 className="label order__log-title">How it was decided</h2>
        <ol className="saga">
          {steps.map((s) => (
            <li key={s.key} className={`saga__step saga__step--${s.state}`}>
              <StepMark state={s.state} />
              <span className="saga__service">{s.service}</span>
              <span className="saga__text">
                <span className="saga__title">{s.title}</span>
                <span className="saga__detail">{s.detail}</span>
              </span>
              <span className="saga__time num">{stepTime[s.key] !== undefined ? `+${formatElapsed(stepTime[s.key]!)}` : ''}</span>
            </li>
          ))}
        </ol>
        <p className="saga__footnote">
          Steps are marked from what the API can prove: the order reports only its status and reason, the notification
          is found in your notifications. Times are measured by this browser from the moment you pressed Place order;
          polling adds up to half a second.
        </p>
      </section>

      <aside className="order__side">
        {placedHere ? (
          !narrow && chrono
        ) : (
          <p className="order__untimed">
            Not timed: this order was placed {final ? 'and settled ' : ''}outside this tab. Placed{' '}
            {new Date(order.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'medium' })} (server clock).
          </p>
        )}

        <OrderLines order={order} />

      </aside>
    </div>
  );
}

/**
 * M8.5: cancel while PENDING. Two steps (Cancel order → Yes, cancel / Keep it) so a stray click on a
 * page that changes under the pointer cannot cancel. The race with the saga is real: the order may be
 * confirmed between the click and the request. The backend decides (409); we say so plainly.
 */
function CancelControl({ token, orderId, onCancelled }: { token: string; orderId: string; onCancelled: (o: Order) => void }) {
  const [asking, setAsking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<Error | null>(null);

  const confirmCancel = async () => {
    setBusy(true);
    setError(null);
    try {
      const { data } = await cancelOrder(token, orderId);
      onCancelled(data);
    } catch (e) {
      setError(e as Error);
      setBusy(false);
    }
  };

  const tooLate = error instanceof ApiError && error.status === 409;
  const decidedAs = tooLate && typeof error.body?.orderStatus === 'string' ? error.body.orderStatus.toLowerCase() : null;

  return (
    <div className="cancel">
      {!asking ? (
        <button type="button" className="button" onClick={() => setAsking(true)}>
          Cancel order
        </button>
      ) : (
        <div className="cancel__ask" role="group" aria-label="Cancel this order?">
          <p className="cancel__question">Cancel this order? Any stock held is put back and any charge refunded.</p>
          <div className="cancel__actions">
            <button type="button" className="button button--danger" onClick={confirmCancel} disabled={busy}>
              {busy ? 'Cancelling…' : 'Yes, cancel'}
            </button>
            <button type="button" className="button" onClick={() => setAsking(false)} disabled={busy}>
              Keep it
            </button>
          </div>
        </div>
      )}
      {tooLate ? (
        <p className="notice" role="status">
          Too late: the services had already {decidedAs ? `${decidedAs} it` : 'decided it'}. The page shows the result in a moment.
        </p>
      ) : (
        error && <Problem error={error} context="order" />
      )}
    </div>
  );
}

function OrderLines({ order }: { order: Order }) {
  return (
    <div className="lines">
      <p className="label">Lines</p>
      <ul>
        {order.items.map((l) => (
          <li key={l.productId}>
            <ProductPhoto productId={l.productId} name={l.productName} size="thumb" />
            <span className="lines__name">
              {l.productName} <span className="muted">× {l.quantity}</span>
            </span>
            <span className="num">{formatMoney(l.unitPrice * l.quantity, order.currency)}</span>
          </li>
        ))}
      </ul>
      <p className="lines__total">
        <span>Total</span>
        <strong className="display num">{formatMoney(order.totalAmount, order.currency)}</strong>
      </p>
      <p className="muted lines__placed">Placed {new Date(order.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'medium' })}</p>
    </div>
  );
}
