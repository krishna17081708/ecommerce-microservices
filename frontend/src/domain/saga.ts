import type { CancelReason, Notification, Order } from '../api/types';
import { formatMoney } from './money';

/**
 * Turns what the API knows about an order into the saga steps the order page draws.
 *
 * The order API reports only `status` and `cancelReason`, not each service's step. So a step is
 * drawn as done only when the final state PROVES it (docs/design.md §3):
 * - CONFIRMED needs PaymentSucceeded, which needs StockReserved → stock reserved and wallet charged;
 * - CANCELLED/OUT_OF_STOCK → Inventory said StockRejected, Payment never ran;
 * - CANCELLED/PAYMENT_FAILED → stock was reserved, the charge failed, Inventory releases the stock
 *   when it sees OrderCancelled (compensation; this page cannot observe the release itself);
 * - CANCELLED/TIMEOUT → no answer within 2 minutes; we cannot know how far the other services got.
 * - CANCELLED/CANCELLED_BY_CUSTOMER (M8.5) → the customer cancelled while PENDING; Inventory may or may
 *   not have held stock yet, Payment may or may not have charged. Both undo their step on OrderCancelled,
 *   but the order API cannot say which had happened, so both are drawn 'unknown' with honest text.
 * The notification step is proved separately, by finding the notification in GET /notifications.
 */
export type StepState = 'done' | 'failed' | 'compensated' | 'skipped' | 'waiting' | 'unknown';
export type Service = 'Order' | 'Inventory' | 'Payment' | 'Notification';

export interface SagaStep {
  key: 'accepted' | 'stock' | 'payment' | 'outcome' | 'notification';
  service: Service;
  title: string;
  detail: string;
  state: StepState;
}

export interface NotificationEvidence {
  /** The notification for this order, once found. */
  found: Notification | null;
  /** True once we stopped looking (final order and enough attempts). */
  gaveUp: boolean;
}

export function deriveSteps(order: Order, evidence: NotificationEvidence): SagaStep[] {
  const total = formatMoney(order.totalAmount, order.currency);
  const units = order.items.reduce((sum, line) => sum + line.quantity, 0);
  const unitsText = `${units} ${units === 1 ? 'unit' : 'units'}`;

  const accepted: SagaStep = {
    key: 'accepted',
    service: 'Order',
    title: 'Order accepted',
    detail: `Saved as PENDING with an OrderCreated event, ${total}`,
    state: 'done',
  };

  let stock: SagaStep;
  let payment: SagaStep;
  let outcome: SagaStep;

  if (order.status === 'PENDING') {
    stock = step('stock', 'Inventory', 'Reserving stock', `Holding ${unitsText} or rejecting the order`, 'waiting');
    payment = step('payment', 'Payment', 'Charging the wallet', 'Starts once the stock is reserved', 'waiting');
    outcome = step('outcome', 'Order', 'Deciding', 'Confirms or cancels when the last answer arrives', 'waiting');
  } else if (order.status === 'CONFIRMED') {
    stock = step('stock', 'Inventory', 'Stock reserved', `${unitsText} held, then committed`, 'done');
    payment = step('payment', 'Payment', 'Wallet charged', `${total} taken from the wallet`, 'done');
    outcome = step('outcome', 'Order', 'Confirmed', 'Final: the order cannot change any more', 'done');
  } else {
    switch (order.cancelReason) {
      case 'OUT_OF_STOCK':
        stock = step('stock', 'Inventory', 'Not enough stock', 'Inventory rejected the order; nothing was held', 'failed');
        payment = step('payment', 'Payment', 'Not charged', 'Payment never ran: there was nothing to pay for', 'skipped');
        outcome = step('outcome', 'Order', 'Cancelled', 'Out of stock', 'failed');
        break;
      case 'PAYMENT_FAILED':
        stock = step(
          'stock',
          'Inventory',
          'Stock reserved, then released',
          `${unitsText} ${units === 1 ? 'was' : 'were'} held; Inventory puts them back when it sees the cancellation`,
          'compensated',
        );
        payment = step('payment', 'Payment', 'Charge failed', 'No wallet, or not enough money in it; nothing was taken', 'failed');
        outcome = step('outcome', 'Order', 'Cancelled', 'Payment failed', 'failed');
        break;
      case 'CANCELLED_BY_CUSTOMER':
        stock = step('stock', 'Inventory', 'Released if it was held', 'Any stock reserved for this order is put back when Inventory sees the cancellation', 'unknown');
        payment = step('payment', 'Payment', 'Refunded if it was charged', 'A charge that already went through is refunded; otherwise none is made', 'unknown');
        outcome = step('outcome', 'Order', 'Cancelled', 'You cancelled it while it was still pending', 'failed');
        break;
      default: // TIMEOUT (or a reason this UI does not know yet)
        stock = step(
          'stock',
          'Inventory',
          'No answer in time',
          'Any stock that was held is released when the order is cancelled',
          'unknown',
        );
        payment = step('payment', 'Payment', 'No answer in time', 'If a charge arrived late, it is refunded', 'unknown');
        outcome = step('outcome', 'Order', 'Cancelled', 'Timed out after 2 minutes without an answer', 'failed');
    }
  }

  const expectedType = order.status === 'CONFIRMED' ? 'ORDER_CONFIRMED' : 'ORDER_CANCELLED';
  let notification: SagaStep;
  if (order.status === 'PENDING') {
    notification = step('notification', 'Notification', 'Message', 'Sent after the order settles', 'waiting');
  } else if (evidence.found) {
    notification = step('notification', 'Notification', 'Message sent', `${evidence.found.type}: “${evidence.found.message}”`, 'done');
  } else if (evidence.gaveUp) {
    notification = step('notification', 'Notification', 'Message not seen yet', `No ${expectedType} found so far; check My notifications later`, 'unknown');
  } else {
    notification = step('notification', 'Notification', 'Sending message', `Looking for ${expectedType}`, 'waiting');
  }

  return [accepted, stock, payment, outcome, notification];
}

function step(key: SagaStep['key'], service: Service, title: string, detail: string, state: StepState): SagaStep {
  return { key, service, title, detail, state };
}

export function isFinal(order: Pick<Order, 'status'>): boolean {
  return order.status !== 'PENDING';
}

/** One plain sentence under the big status word. */
export function summarize(order: Order, wallet: { balance: number } | 'none' | null): string {
  if (order.status === 'PENDING') return 'Accepted at once. Inventory and Payment are deciding it now.';
  if (order.status === 'CONFIRMED') return 'Stock reserved, wallet charged, order final.';
  switch (order.cancelReason) {
    case 'OUT_OF_STOCK':
      return 'There was not enough stock for every line, so nothing was held and nothing was charged.';
    case 'PAYMENT_FAILED':
      if (wallet === 'none') {
        return 'Payment has no wallet for this account, so the charge failed and the stock was put back.';
      }
      if (wallet && wallet.balance < order.totalAmount) {
        return `The wallet holds ${formatMoney(wallet.balance, order.currency)}, less than the ${formatMoney(order.totalAmount, order.currency)} total, so the charge failed and the stock was put back.`;
      }
      return 'The charge failed, so the order was cancelled and the stock was put back.';
    case 'CANCELLED_BY_CUSTOMER':
      return 'You cancelled it while it was still pending. Any stock held for it is put back and any charge is refunded.';
    default:
      return 'No final answer arrived within 2 minutes, so the order cancelled itself. Held stock is released and a late charge is refunded.';
  }
}

const REASONS: Record<CancelReason, string> = {
  OUT_OF_STOCK: 'out of stock',
  PAYMENT_FAILED: 'payment failed',
  TIMEOUT: 'timed out',
  CANCELLED_BY_CUSTOMER: 'cancelled by you',
};

/** Cancel reason as words: OUT_OF_STOCK → "out of stock". */
export function reasonText(reason: CancelReason | null): string | null {
  return reason ? (REASONS[reason] ?? reason.toLowerCase().replace(/_/g, ' ')) : null;
}
