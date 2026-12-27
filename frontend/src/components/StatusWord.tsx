import type { CancelReason, OrderStatus } from '../api/types';
import { reasonText } from '../domain/saga';

const WORDS: Record<OrderStatus, string> = { PENDING: 'Pending', CONFIRMED: 'Confirmed', CANCELLED: 'Cancelled' };
/** The status as a word in its outcome colour. Colour is never the only signal: the word says it. */
export function StatusWord({
  status,
  reason,
  size = 'small',
}: {
  status: OrderStatus;
  reason?: CancelReason | null;
  size?: 'small' | 'large';
}) {
  const r = reasonText(reason ?? null);
  return (
    <span className={`status status--${status.toLowerCase()} status--${size}`}>
      {WORDS[status]}
      {r && size === 'small' && <span className="status__reason">, {r}</span>}
    </span>
  );
}
