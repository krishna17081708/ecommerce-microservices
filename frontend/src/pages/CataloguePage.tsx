import { useCallback, useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { listMyOrders, listProducts, placeOrder } from '../api/concord';
import type { Order, Product } from '../api/types';
import { useSession } from '../auth/AuthContext';
import { useWallet } from '../auth/WalletContext';
import { Chronograph } from '../components/Chronograph';
import { Problem } from '../components/Problem';
import { ProductPhoto } from '../components/ProductPhoto';
import { QuantityStepper } from '../components/QuantityStepper';
import { StatusWord } from '../components/StatusWord';
import { formatMoney, sumLines } from '../domain/money';
import { getTimeline, updateTimeline } from '../domain/timeline';
import { useLoad } from '../hooks/useLoad';

const MAX_PER_LINE = 100; // the Order API's limit per line

export function CataloguePage() {
  const { token } = useSession();
  const navigate = useNavigate();
  const walletOpening = useWallet().state.status === 'opening';
  const products = useLoad((signal) => listProducts(signal).then((r) => r.data), []);
  const lastOrder = useLoad(
    (signal) => listMyOrders(token, 1, signal).then((r) => r.data[0] ?? null),
    [token],
  );
  const [quantities, setQuantities] = useState<Record<string, number>>({});
  const [placing, setPlacing] = useState(false);
  const [orderError, setOrderError] = useState<Error | null>(null);

  const list = useMemo(() => products.data ?? [], [products.data]);
  const loadedAt = products.loadedAt;

  const lines = list
    .filter((p) => (quantities[p.id] ?? 0) > 0)
    .map((p) => ({ product: p, quantity: quantities[p.id], price: p.price }));
  const total = sumLines(lines);
  const currency = lines[0]?.product.currency ?? list[0]?.currency ?? 'INR';
  const overStock = lines.filter((l) => l.quantity > l.product.available);

  const setQty = useCallback((id: string, n: number) => {
    setOrderError(null);
    setQuantities((q) => ({ ...q, [id]: n }));
  }, []);


  const submit = async () => {
    if (lines.length === 0) return;
    setPlacing(true);
    setOrderError(null);
    const placedAt = Date.now();
    try {
      const { data: order } = await placeOrder(
        token,
        lines.map((l) => ({ productId: l.product.id, quantity: l.quantity })),
      );
      updateTimeline(order.orderId, { placedAt, acceptedAt: Date.now() });
      navigate(`/orders/${order.orderId}`);
    } catch (err) {
      setOrderError(err as Error);
      setPlacing(false);
    }
  };

  return (
    <div className="catalogue">
      <section className="catalogue__list" aria-labelledby="catalogue-title">
        <div className="page-head">
          <h1 id="catalogue-title" className="display">
            The catalogue
          </h1>
          <p className="lede">
            Units in reserve come live from the Inventory service.{' '}
            {loadedAt && (
              <span className="muted">
                Read at {loadedAt.toLocaleTimeString('en-GB')}.{' '}
                <button type="button" className="button button--link" onClick={products.reload}>
                  Refresh
                </button>
              </span>
            )}
          </p>
        </div>

        {products.error && <Problem error={products.error} onRetry={products.reload} />}
        {products.loading && !products.data && <CatalogueSkeleton />}
        {products.data && list.length === 0 && <p className="empty">The catalogue is empty. Is the inventory seed loaded?</p>}

        {list.length > 0 && (
          <ul className="product-list">
            {list.map((p) => (
              <ProductRow key={p.id} product={p} quantity={quantities[p.id] ?? 0} onChange={(n) => setQty(p.id, n)} />
            ))}
          </ul>
        )}
      </section>

      <aside className="slip" aria-labelledby="slip-title">
        <h2 id="slip-title" className="label">
          Order slip
        </h2>
        {lines.length === 0 ? (
          <p className="slip__empty">Choose quantities in the catalogue. Nothing is held until you place the order.</p>
        ) : (
          <ul className="slip__lines">
            {lines.map((l) => (
              <li key={l.product.id}>
                <span>
                  {l.product.name} <span className="muted">× {l.quantity}</span>
                </span>
                <span className="num">{formatMoney(l.price * l.quantity, l.product.currency)}</span>
              </li>
            ))}
          </ul>
        )}
        <div className="slip__total">
          <span>Total</span>
          <strong className="display num">{formatMoney(total, currency)}</strong>
        </div>
        {overStock.length > 0 && (
          <p className="slip__warning">
            More {overStock.map((l) => l.product.name).join(', ')} than in reserve: Inventory will reject this order and
            it will end cancelled, out of stock.
          </p>
        )}
        {orderError && <Problem error={orderError} context="order" />}
        <button type="button" className="button button--primary button--wide" disabled={lines.length === 0 || placing || walletOpening} onClick={submit}>
          {placing ? 'Placing order…' : walletOpening ? 'Opening your wallet…' : 'Place order'}
        </button>
        <p className="slip__note">
          {walletOpening
            ? 'Your new account’s wallet is being opened by the Payment service; this takes a moment after sign-up.'
            : 'Accepted at once as pending; stock and payment decide it within seconds.'}
        </p>

        <LastOrder order={lastOrder.data} />
      </aside>
    </div>
  );
}

function ProductRow({ product, quantity, onChange }: { product: Product; quantity: number; onChange: (n: number) => void }) {
  const low = product.available > 0 && product.available <= 5;
  const out = product.available === 0;
  const over = quantity > product.available;
  return (
    <li className={`product${quantity > 0 ? ' product--chosen' : ''}`}>
      <ProductPhoto productId={product.id} name={product.name} />
      <span className="product__ref">REF. {product.id.toUpperCase()}</span>
      <span className="product__name display">{product.name}</span>
      <span className="product__price num">{formatMoney(product.price, product.currency)}</span>
      <span className={`product__stock${low ? ' product__stock--low' : ''}${out ? ' product__stock--out' : ''}`}>
        <strong className="num">{product.available}</strong> {out ? 'sold out' : 'in reserve'}
      </span>
      <span className="product__qty">
        <QuantityStepper value={quantity} max={MAX_PER_LINE} productName={product.name} onChange={onChange} />
      </span>
      {over && (
        <span className="product__over" role="status">
          Only {product.available} in reserve
        </span>
      )}
    </li>
  );
}

function LastOrder({ order }: { order: Order | null }) {
  if (!order) return null;
  // The dial appears only when this tab timed the order; an untimed order never gets a made-up dial.
  const t = getTimeline(order.orderId);
  const timed = order.status !== 'PENDING' && t.placedAt !== undefined && t.settledAt !== undefined;
  return (
    <Link to={`/orders/${order.orderId}`} className={`last-order${timed ? ' last-order--timed' : ''}`}>
      <span className="last-order__text">
        <span className="label">Your last order</span>
        <StatusWord status={order.status} size="small" />
        <span className="last-order__meta">
          {formatMoney(order.totalAmount, order.currency)} · {new Date(order.createdAt).toLocaleString('en-GB', { dateStyle: 'medium', timeStyle: 'short' })}
        </span>
      </span>
      {timed && (
        <Chronograph
          compact
          startMs={t.placedAt!}
          stopMs={t.settledAt!}
          marks={[{ atMs: t.settledAt! - t.placedAt!, label: 'settled', tone: order.status === 'CONFIRMED' ? 'ok' : 'bad' }]}
          label={order.status === 'CONFIRMED' ? 'Confirmed in' : 'Cancelled in'}
        />
      )}
    </Link>
  );
}

function CatalogueSkeleton() {
  return (
    <ul className="product-list product-list--loading" aria-busy="true" aria-label="Loading the catalogue">
      {Array.from({ length: 5 }, (_, i) => (
        <li key={i} className="product product--skeleton">
          <span className="skeleton skeleton--short" />
          <span className="skeleton" />
        </li>
      ))}
    </ul>
  );
}
