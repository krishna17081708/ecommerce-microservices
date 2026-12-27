import { useState } from 'react';
import { Link } from 'react-router';
import { getConsistency, getOverview, placeDemoOrders } from '../api/admin';
import type { ConsistencyReport, DemoBatch, Overview, Section } from '../api/adminTypes';
import { useSession } from '../auth/AuthContext';
import { OpsStatus } from '../components/OpsStatus';
import { Problem } from '../components/Problem';
import { StepMark } from '../components/StepMark';
import { describeError } from '../domain/errors';
import { formatMoney } from '../domain/money';
import { adminReason, formatAge, inPipelineOrder, ruleMark, secondsBetween, serviceName, shortCustomer, shortId, verdict } from '../domain/ops';
import { usePoll } from '../hooks/usePoll';

export const OVERVIEW_INTERVAL_MS = 2000;
export const REPORT_INTERVAL_MS = 10_000;
const DEMO_SIZES = [5, 10, 20] as const;

/**
 * The operations dashboard (M9): every service's health, orders by state with the stuck ones first,
 * stock, payments, dead letters, and the consistency report. It refreshes itself every 2 s, so a crash
 * shows here within a poll or two, and so does the recovery.
 */
export function AdminDashboardPage() {
  const { token } = useSession();
  const overview = usePoll((signal) => getOverview(token, signal).then((r) => r.data), OVERVIEW_INTERVAL_MS, [token]);
  const report = usePoll((signal) => getConsistency(token, signal).then((r) => r.data), REPORT_INTERVAL_MS, [token]);
  const o = overview.data;

  return (
    <div className="ops">
      <div className="ops__head">
        <div>
          <h1 className="display">Operations</h1>
          <Freshness okAt={overview.okAt} error={overview.error} />
        </div>
        <DemoLoad token={token} onPlaced={overview.refresh} />
      </div>

      {!o && overview.error && <Problem error={overview.error} context="load" onRetry={overview.refresh} />}
      {!o && !overview.error && <p className="muted">Asking every service…</p>}

      {o && (
        <>
          <Services overview={o} />
          <div className="ops__split">
            <div className="ops__main">
              <Orders overview={o} />
              <RecentOrders overview={o} />
            </div>
            <aside className="ops__side" aria-label="Stock, payments and messages">
              <Stock overview={o} />
              <Counts title="Reservations" section={o.reservations} />
              <Counts title="Payments" section={o.payments} />
              <DeadLetters overview={o} />
              <EventLog overview={o} />
            </aside>
          </div>
        </>
      )}
      <Consistency report={report.data} error={report.error} okAt={report.okAt} onCheck={report.refresh} />
    </div>
  );
}

// ---------------------------------------------------------------- head

function Freshness({ okAt, error }: { okAt: Date | null; error: Error | null }) {
  const time = okAt?.toLocaleTimeString('en-GB');
  if (error && okAt) {
    return (
      <p className="ops__fresh ops__fresh--stale" role="status">
        Not updated since {time}: {describeError(error, 'load').title.toLowerCase()}. Still trying every 2 s.
      </p>
    );
  }
  return (
    <p className="ops__fresh" aria-live="off">
      {okAt ? <>Live, every 2 s. Updated <span className="num">{time}</span></> : 'Live, every 2 s.'}
    </p>
  );
}

function DemoLoad({ token, onPlaced }: { token: string; onPlaced: () => void }) {
  const [count, setCount] = useState<number>(10);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<DemoBatch | null>(null);
  const [error, setError] = useState<Error | null>(null);

  const place = async () => {
    setBusy(true);
    setError(null);
    try {
      const { data } = await placeDemoOrders(token, count);
      setResult(data);
      onPlaced();
    } catch (err) {
      setError(err as Error);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="demo">
      <p className="label" id="demo-label">
        Demo traffic
      </p>
      <div className="demo__controls">
        <div className="segmented segmented--three" role="group" aria-labelledby="demo-label">
          {DEMO_SIZES.map((n) => (
            <button key={n} type="button" aria-pressed={count === n} onClick={() => setCount(n)}>
              {n}
            </button>
          ))}
        </div>
        <button type="button" className="button button--primary" disabled={busy} onClick={place}>
          {busy ? 'Placing…' : `Place ${count} orders`}
        </button>
      </div>
      <p className="demo__result" role="status">
        {result && !error && (
          <>
            {result.placed.length} placed in <span className="num">{result.tookMs}</span> ms
            {result.failed.length > 0 && (
              <span className="tone-bad">
                , {result.failed.length} refused ({result.failed[0].reason})
              </span>
            )}
            . Random demo customers, so some are meant to be cancelled.
          </>
        )}
        {error && (
          <span className="tone-bad">
            {describeError(error, 'load').title}. {describeError(error, 'load').body}
          </span>
        )}
      </p>
    </div>
  );
}

// ---------------------------------------------------------------- services

function Services({ overview }: { overview: Overview }) {
  const services = inPipelineOrder(overview.services);
  const down = services.filter((s) => !s.up);
  return (
    <section className="ops-section" aria-labelledby="services-title">
      <h2 className="ops-section__title" id="services-title">
        Services
        <span className={down.length ? 'ops-section__count tone-bad' : 'ops-section__count'}>
          {down.length ? `${down.length} down` : 'all up'}
        </span>
      </h2>
      <ul className="services" aria-label="Service health">
        {services.map((s) => (
          <li key={s.name} className={s.up ? 'service' : 'service service--down'}>
            <StepMark state={s.up ? 'done' : 'failed'} />
            <span className="service__name">{serviceName(s.name)}</span>
            <span className="service__state num">{s.up ? (s.name === 'admin' ? 'this page' : `${s.latencyMs} ms`) : 'Down'}</span>
            {!s.up && s.detail && <span className="service__detail">{s.detail}</span>}
          </li>
        ))}
      </ul>
    </section>
  );
}

// ---------------------------------------------------------------- orders

function Orders({ overview }: { overview: Overview }) {
  const section = overview.orders;
  if (!section.data) return <Unavailable title="Orders" error={section.error} service="Order" />;
  const { summary, stuck, stuckAfterSeconds } = section.data;
  const reasons = Object.entries(summary.cancelledByReason).filter(([, n]) => n > 0);
  return (
    <section className="ops-section" aria-labelledby="orders-title">
      <h2 className="ops-section__title" id="orders-title">
        Orders
        <span className="ops-section__count num">{summary.total} in total</span>
      </h2>
      <dl className="register">
        <div className="register__cell">
          <dt>Pending</dt>
          <dd className={summary.pending > 0 ? 'num tone-steel' : 'num'}>{summary.pending}</dd>
        </div>
        <div className="register__cell">
          <dt>Confirmed</dt>
          <dd className="num">{summary.byStatus.CONFIRMED ?? 0}</dd>
        </div>
        <div className="register__cell">
          <dt>Cancelled</dt>
          <dd className="num">{summary.byStatus.CANCELLED ?? 0}</dd>
        </div>
      </dl>
      {reasons.length > 0 && (
        <p className="register__note">
          Cancelled because:{' '}
          {reasons.map(([reason, n], i) => (
            <span key={reason}>
              {i > 0 && ' · '}
              {adminReason(reason)} <span className="num">{n}</span>
            </span>
          ))}
        </p>
      )}

      {stuck.length > 0 ? (
        <div className="stuck" role="region" aria-labelledby="stuck-title">
          <h3 className="stuck__title" id="stuck-title">
            {stuck.length === 1 ? '1 order is stuck' : `${stuck.length} orders are stuck`}
          </h3>
          <p className="stuck__body">
            Pending for more than {stuckAfterSeconds} s. Nothing is lost: each one finishes when the service it waits on is
            back, or is cancelled by the timeout after {formatAge(summary.timeoutSeconds)}.
          </p>
          <table className="ledger ledger--tight">
            <caption className="visually-hidden">Stuck orders, oldest first</caption>
            <thead>
              <tr>
                <th scope="col">Order</th>
                <th scope="col">Customer</th>
                <th scope="col" className="ledger__num">
                  Pending for
                </th>
              </tr>
            </thead>
            <tbody>
              {stuck.slice(0, 8).map((s) => (
                <tr key={s.orderId}>
                  <td>
                    <OrderLink id={s.orderId} />
                  </td>
                  <td className="ops-data" title={s.customerId}>
                    {shortCustomer(s.customerId)}
                  </td>
                  <td className="ledger__num num tone-bad">{formatAge(s.ageSeconds)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {stuck.length > 8 && <p className="muted">and {stuck.length - 8} more</p>}
        </div>
      ) : (
        <p className="calm">
          <StepMark state="done" />
          {summary.pending === 0 ? 'Nothing pending.' : `Nothing stuck: ${summary.pending} pending for under ${stuckAfterSeconds} s.`}
        </p>
      )}
    </section>
  );
}

function RecentOrders({ overview }: { overview: Overview }) {
  const section = overview.recentOrders;
  if (!section.data) return <Unavailable title="Latest orders" error={section.error} service="Order" />;
  return (
    <section className="ops-section" aria-labelledby="recent-title">
      <h2 className="ops-section__title" id="recent-title">
        Latest orders
      </h2>
      {section.data.length === 0 ? (
        <p className="muted">No orders yet. Place some demo orders to see the saga run.</p>
      ) : (
        <table className="ledger ledger--tight">
          <caption className="visually-hidden">The latest orders, newest first; open one to see its event trace</caption>
          <thead>
            <tr>
              <th scope="col">Order</th>
              <th scope="col">Customer</th>
              <th scope="col" className="ledger__num">
                Total
              </th>
              <th scope="col">Status</th>
              <th scope="col" className="ledger__num">
                Placed
              </th>
            </tr>
          </thead>
          <tbody>
            {section.data.map((order) => (
              <tr key={order.orderId} className="recent">
                <td className="recent__id">
                  <OrderLink id={order.orderId} />
                </td>
                <td className="recent__customer ops-data" title={order.customerId}>
                  {shortCustomer(order.customerId)}
                </td>
                <td className="recent__total ledger__num num">{formatMoney(order.totalAmount, order.currency)}</td>
                <td className="recent__status">
                  <OpsStatus status={order.status} reason={order.cancelReason} />
                </td>
                <td className="recent__age ledger__num num muted">{formatAge(secondsBetween(order.createdAt, overview.generatedAt))} ago</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}

function OrderLink({ id }: { id: string }) {
  return (
    <Link to={`/admin/orders/${id}`} className="ops-link">
      <code>{shortId(id)}</code>
      <span className="visually-hidden"> (open the trace of order {id})</span>
    </Link>
  );
}

// ---------------------------------------------------------------- side column

function Stock({ overview }: { overview: Overview }) {
  const section = overview.stock;
  if (!section.data) return <Unavailable title="Stock" error={section.error} service="Inventory" />;
  return (
    <section className="ops-section" aria-labelledby="stock-title">
      <h2 className="ops-section__title" id="stock-title">
        Stock
      </h2>
      <table className="ledger ledger--tight ledger--compact">
        <caption className="visually-hidden">
          Stock per product. Held is what reservations hold; a product reconciles when received minus available equals held.
        </caption>
        <thead>
          <tr>
            <th scope="col">Product</th>
            <th scope="col" className="ledger__num">
              Free
            </th>
            <th scope="col" className="ledger__num">
              Held
            </th>
            <th scope="col" className="ledger__num">
              <span className="visually-hidden">Reconciles</span>
            </th>
          </tr>
        </thead>
        <tbody>
          {section.data.map((p) => (
            <tr key={p.productId}>
              <td>
                {p.name}
                <span className="ledger__date">of {p.stockReceived} received</span>
              </td>
              <td className={p.available === 0 ? 'ledger__num num tone-bad' : 'ledger__num num'}>{p.available}</td>
              <td className="ledger__num num">{p.reserved + p.committed}</td>
              <td className="ledger__num">
                <StepMark state={p.reconciles ? 'done' : 'failed'} />
                <span className="visually-hidden">{p.reconciles ? 'reconciles' : 'does not reconcile'}</span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  );
}

const COUNT_WORDS: Record<string, string> = {
  RESERVED: 'Reserved',
  COMMITTED: 'Committed',
  RELEASED: 'Released',
  REJECTED: 'Rejected',
  CANCELLED: 'Cancelled',
  CHARGED: 'Charged',
  REFUNDED: 'Refunded',
  FAILED: 'Failed',
  CANCELLED_BEFORE_CHARGE: 'Cancelled before charge',
};

function Counts({ title, section }: { title: string; section: Section<Record<string, number>> }) {
  if (!section.data) return <Unavailable title={title} error={section.error} service={title === 'Payments' ? 'Payment' : 'Inventory'} />;
  const entries = Object.entries(section.data).sort(([, a], [, b]) => b - a);
  return (
    <section className="ops-section" aria-labelledby={`${title}-title`}>
      <h2 className="ops-section__title" id={`${title}-title`}>
        {title}
      </h2>
      {entries.length === 0 ? (
        <p className="muted">None yet.</p>
      ) : (
        <dl className="tally">
          {entries.map(([k, n]) => (
            <div key={k} className="tally__row">
              <dt>{COUNT_WORDS[k] ?? k}</dt>
              <dd className="num">{n}</dd>
            </div>
          ))}
        </dl>
      )}
    </section>
  );
}

function DeadLetters({ overview }: { overview: Overview }) {
  const section = overview.deadLetters;
  if (!section.data) return <Unavailable title="Dead letters" error={section.error} service="Admin" />;
  const { total, latest } = section.data;
  return (
    <section className="ops-section" aria-labelledby="dlt-title">
      <h2 className="ops-section__title" id="dlt-title">
        Dead letters
        <span className={total ? 'ops-section__count tone-bad num' : 'ops-section__count num'}>{total}</span>
      </h2>
      {total === 0 ? (
        <p className="muted">None. Every record was processed.</p>
      ) : (
        <ul className="dead">
          {latest.map((d) => (
            <li key={`${d.topic}-${d.partition}-${d.offset}`} className="dead__item">
              <span className="dead__what">
                {d.eventType ?? 'Unreadable record'} <span className="muted">on {d.originalTopic ?? d.topic}</span>
              </span>
              <span className="dead__why">{d.exceptionMessage ?? d.exceptionClass ?? 'no reason recorded'}</span>
              <span className="ledger__date">
                {d.consumerGroup ?? 'unknown consumer'} gave up at {new Date(d.receivedAt).toLocaleTimeString('en-GB')}
              </span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

function EventLog({ overview }: { overview: Overview }) {
  const section = overview.eventLog;
  if (!section.data) return <Unavailable title="Event log" error={section.error} service="Admin" />;
  const { records, distinctEvents, lastReceivedAt } = section.data;
  return (
    <section className="ops-section" aria-labelledby="log-title">
      <h2 className="ops-section__title" id="log-title">
        Event log
      </h2>
      <dl className="tally">
        <div className="tally__row">
          <dt>Kafka records read</dt>
          <dd className="num">{records}</dd>
        </div>
        <div className="tally__row">
          <dt>Distinct events</dt>
          <dd className="num">{distinctEvents}</dd>
        </div>
        <div className="tally__row">
          <dt>Last record</dt>
          <dd className="num">{lastReceivedAt ? new Date(lastReceivedAt).toLocaleTimeString('en-GB') : 'none yet'}</dd>
        </div>
      </dl>
      {records > distinctEvents && (
        <p className="register__note">
          {records - distinctEvents} redelivered {records - distinctEvents === 1 ? 'copy' : 'copies'}: each was skipped by
          its consumer's inbox.
        </p>
      )}
    </section>
  );
}

function Unavailable({ title, error, service }: { title: string; error: string | null; service: string }) {
  return (
    <section className="ops-section ops-section--missing" aria-label={`${title}: unavailable`}>
      <h2 className="ops-section__title">
        {title}
        <span className="ops-section__count tone-bad">unavailable</span>
      </h2>
      <p className="calm">
        <StepMark state="unknown" />
        {service} did not answer ({error ?? 'no reason given'}). The rest of the page still works.
      </p>
    </section>
  );
}

// ---------------------------------------------------------------- consistency

function Consistency({
  report,
  error,
  okAt,
  onCheck,
}: {
  report: ConsistencyReport | null;
  error: Error | null;
  okAt: Date | null;
  onCheck: () => void;
}) {
  const v = report ? verdict(report.rules) : null;
  return (
    <section className="ops-section consistency" aria-labelledby="consistency-title">
      <div className="consistency__head">
        <h2 className="ops-section__title" id="consistency-title">
          Consistency
        </h2>
        {v && <p className={`consistency__verdict consistency__verdict--${v.tone}`}>{v.word}</p>}
        <button type="button" className="button button--quiet" onClick={onCheck}>
          Check now
        </button>
      </div>
      {report && (
        <p className="consistency__meta">
          The six rules from the design, checked on every service's own data every 10 s. Last check{' '}
          <span className="num">{okAt?.toLocaleTimeString('en-GB')}</span>: {report.settledOrders} settled orders judged,{' '}
          {report.inFlightOrders} in flight (changed in the last {report.settleGraceSeconds} s, judged next time),{' '}
          {report.kafkaRecords} Kafka records, {report.duplicatesSkipped} duplicates skipped.
        </p>
      )}
      {!report && error && <Problem error={error} context="load" onRetry={onCheck} />}
      {!report && !error && <p className="muted">Running the first check…</p>}
      {report && error && (
        <p className="ops__fresh--stale">This is the previous report: the last check failed ({describeError(error, 'load').title.toLowerCase()}).</p>
      )}
      {report && (
        <ol className="rules">
          {report.rules.map((rule) => (
            <li key={rule.id} className={`rule rule--${rule.status.toLowerCase()}`}>
              <StepMark state={ruleMark(rule.status)} />
              <div className="rule__body">
                <p className="rule__title">{rule.title}</p>
                <p className="rule__note">
                  {rule.status === 'UNKNOWN' ? rule.note : `${rule.checked} checked${rule.note ? `. ${rule.note}` : ''}`}
                </p>
                {rule.violations.length > 0 && (
                  <ul className="rule__violations">
                    {rule.violations.map((line) => (
                      <li key={line}>{line}</li>
                    ))}
                    {rule.violationCount > rule.violations.length && (
                      <li className="muted">and {rule.violationCount - rule.violations.length} more</li>
                    )}
                  </ul>
                )}
              </div>
            </li>
          ))}
        </ol>
      )}
      {report && report.warnings.length > 0 && (
        <ul className="consistency__warnings" aria-label="Warnings">
          {report.warnings.map((w) => (
            <li key={w}>{w}</li>
          ))}
        </ul>
      )}
    </section>
  );
}
