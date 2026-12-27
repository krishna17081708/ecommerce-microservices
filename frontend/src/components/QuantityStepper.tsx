import { Icon } from './Icon';

/** − [n] + for one catalogue row. Max is the stock in reserve, capped at the API's 100 per line. */
export function QuantityStepper({
  value,
  max,
  productName,
  onChange,
}: {
  value: number;
  max: number;
  productName: string;
  onChange: (next: number) => void;
}) {
  const limit = Math.min(max, 100);
  const set = (n: number) => onChange(Math.max(0, Math.min(limit, Number.isFinite(n) ? Math.trunc(n) : 0)));
  const inputId = `qty-${productName.replace(/\W+/g, '-').toLowerCase()}`;

  return (
    <div className="stepper">
      <button type="button" className="stepper__button" onClick={() => set(value - 1)} disabled={value <= 0} aria-label={`One fewer ${productName}`}>
        <Icon name="minus" size={16} />
      </button>
      <label htmlFor={inputId} className="visually-hidden">
        Quantity of {productName}
      </label>
      <input
        id={inputId}
        className="stepper__input"
        type="number"
        inputMode="numeric"
        min={0}
        max={limit}
        value={value}
        disabled={limit === 0}
        onChange={(e) => set(e.target.valueAsNumber)}
        onFocus={(e) => e.target.select()}
      />
      <button type="button" className="stepper__button" onClick={() => set(value + 1)} disabled={value >= limit} aria-label={`One more ${productName}`}>
        <Icon name="plus" size={16} />
      </button>
    </div>
  );
}
