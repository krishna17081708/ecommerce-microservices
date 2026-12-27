import { Link, useParams } from 'react-router';
import { getTrace } from '../api/admin';
import type { AdminOrder, HandledBy, Trace, TraceEvent } from '../api/adminTypes';
import { ApiError } from '../api/client';
import { useSession } from '../auth/AuthContext';
import { CopyId } from '../components/CopyId';
import { Problem } from '../components/Problem';
import { StepMark } from '../components/StepMark';
import { formatMoney } from '../domain/money';
import { eventPhrase, formatOffset, handlingMark, serviceName, shortId } from '../domain/ops';
import { usePoll } from '../hooks/usePoll';
import { OpsStatus } from '../components/OpsStatus';

export const TRACE_INTERVAL_MS = 2000;

/**
 * One order's story, from the admin service's own copy of every Kafka record: each event in the order
 * it happened, which service produced it, and which services have handled it (from their inboxes).
 * Refreshes every 2 s, so an order stuck behind a crashed service visibly completes when it comes back.
 */
export function AdminTracePage() {
  const { orderId = '' } = useParams();
  const { token } = useSession();
  const trace = usePoll((signal) => getTrace(token, orderId, signal).then((r) => r.data), TRACE_INTERVAL_MS, [token, orderId]);
  const notFound = trace.error instanceof ApiError && trace.error.status === 404;

  return (
    <div className="trace">
      <Link to="/admin" className="back-link">
        Operations
      </Link>
      <h1 className="display">
        Order <code className="trace__id">{shortId(orderId)}</code>
      </h1>

      {notFound && !trace.data && (
        <div className="empty">
          <p>No order and no events with this id.</p>
        </div>
      )}
      {trace.error && !notFound && !trace.data && <Problem error={trace.error} context="load" onRetry={trace.refresh} />}
      {!trace.data && !trace.error && <p className="muted">Reading the event log…</p>}
      {trace.data && <TraceBody trace={trace.data} stale={trace.error !== null} />}
    </div>
  );
}

function TraceBody({ trace, stale }: { trace: Trace; stale: boolean }) {
  const first = trace.events[0];
  const start = first ? Date.parse(first.occurredAt ?? first.receivedAt) : 0;
  const waiting = trace.events.flatMap((e) => e.handledBy).filter((h) => h.status === 'NOT_YET').length;
  return (
    <>
      {stale && <p className="ops__fresh--stale">Showing the last answer: the newest refresh failed. Still trying.</p>}
      <div className="trace__split">
        <section className="trace__events" aria-labelledby="events-title">
          <h2 className="ops-section__title" id="events-title">
            Events
            <span className="ops-section__count num">
              {trace.events.length}
              {waiting > 0 && <span className="tone-steel">, {waiting} still to be handled</span>}
            </span>
          </h2>
          {trace.events.length === 0 ? (
            <p className="muted">No events for this order in the event log yet.</p>
          ) : (
            <ol className="events">
              {trace.events.map((e, i) => (
                <EventRow key={e.eventId ?? `${e.topic}-${i}`} event={e} start={start} />
              ))}
            </ol>
          )}
          {trace.deadLetters.length > 0 && (
            <div className="stuck">
              <h3 className="stuck__title">
                {trace.deadLetters.length === 1 ? '1 dead letter' : `${trace.deadLetters.length} dead letters`} for this order
              </h3>
              <ul className="dead">
                {trace.deadLetters.map((d) => (
                  <li key={`${d.topic}-${d.partition}-${d.offset}`} className="dead__item">
                    <span className="dead__what">
                      {d.eventType ?? 'Unreadable record'} <span className="muted">on {d.originalTopic ?? d.topic}</span>
                    </span>
                    <span className="dead__why">{d.exceptionMessage ?? d.exceptionClass ?? 'no reason recorded'}</span>
                    <span className="ledger__date">{d.consumerGroup ?? 'unknown consumer'} gave up</span>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </section>
        <aside className="trace__order" aria-label="The order">
          {trace.order.data ? (
            <OrderFacts order={trace.order.data} />
          ) : (
            <p className="calm">
              <StepMark state="unknown" />
              The Order service did not answer ({trace.order.error ?? 'no reason given'}); the events still show.
            </p>
          )}
        </aside>
      </div>
    </>
  );
}

function OrderFacts({ order }: { order: AdminOrder }) {
  return (
    <>
      <p className="trace__status">
        <OpsStatus status={order.status} reason={order.cancelReason} />
      </p>
      <dl className="facts">
        <div>
          <dt>Total</dt>
          <dd className="num">{formatMoney(order.totalAmount, order.currency)}</dd>
        </div>
        <div>
          <dt>Customer</dt>
          <dd className="ops-data">{order.customerId}</dd>
        </div>
        <div>
          <dt>Lines</dt>
          <dd>
            {order.items.map((l) => (
              <span key={l.productId} className="facts__line">
                {l.productName} × {l.quantity}
              </span>
            ))}
          </dd>
        </div>
        <div>
          <dt>Placed</dt>
          <dd className="num">{new Date(order.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'medium' })}</dd>
        </div>
        <div>
          <dt>Order id</dt>
          <dd>
            <CopyId value={order.orderId} label="order id" />
          </dd>
        </div>
        {order.correlationId && (
          <div>
            <dt>Correlation id</dt>
            <dd>
              <CopyId value={order.correlationId} label="correlation id" />
              <span className="facts__hint">Search the service logs for it to follow this order there.</span>
            </dd>
          </div>
        )}
      </dl>
    </>
  );
}

function EventRow({ event, start }: { event: TraceEvent; start: number }) {
  const at = Date.parse(event.occurredAt ?? event.receivedAt);
  const duplicates = event.handledBy.reduce((n, h) => n + h.duplicatesSkipped, 0);
  return (
    <li className="event">
      <span className="event__time num">{formatOffset(at - start)}</span>
      <div className="event__body">
        <p className="event__name">{eventPhrase(event.eventType)}</p>
        <p className="event__meta">
          {event.producer ? `${serviceName(event.producer)} published it` : 'Unknown producer'} on{' '}
          <span className="ops-data">{event.topic}</span>
        </p>
        {event.copiesInKafka > 1 && (
          <p className="event__copies">
            Kafka delivered it {event.copiesInKafka} times
            {duplicates > 0 ? `; the inbox skipped ${duplicates === 1 ? 'the copy' : `${duplicates} copies`}` : ''}.
          </p>
        )}
        {event.handledBy.length > 0 ? (
          <ul className="handlers" aria-label="Handled by">
            {event.handledBy.map((h) => (
              <Handler key={h.service} handler={h} start={start} />
            ))}
          </ul>
        ) : (
          <p className="event__meta">No service consumes it.</p>
        )}
        {event.payload !== null && event.payload !== undefined && (
          <details className="event__payload">
            <summary>Payload</summary>
            <pre>{JSON.stringify(event.payload, null, 2)}</pre>
          </details>
        )}
      </div>
    </li>
  );
}

function Handler({ handler, start }: { handler: HandledBy; start: number }) {
  let text: string;
  if (handler.status === 'HANDLED') {
    text = handler.processedAt ? `handled ${formatOffset(Date.parse(handler.processedAt) - start)}` : 'handled';
  } else if (handler.status === 'NOT_YET') {
    text = 'not handled yet';
  } else {
    text = `can’t tell (${handler.error ?? 'service unavailable'})`;
  }
  return (
    <li className={`handler handler--${handler.status.toLowerCase().replace('_', '-')}`}>
      <StepMark state={handlingMark(handler.status)} />
      <span className="handler__service">{serviceName(handler.service)}</span>
      <span className="handler__text num">{text}</span>
    </li>
  );
}
