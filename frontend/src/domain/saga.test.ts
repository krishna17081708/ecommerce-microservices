import { describe, expect, it } from 'vitest';
import type { Order } from '../api/types';
import { order as makeOrder } from '../test/fakeApi';
import { deriveSteps, reasonText, summarize, type NotificationEvidence } from './saga';

const order = (o: Partial<Order> = {}) => makeOrder(o) as Order;
const none: NotificationEvidence = { found: null, gaveUp: false };
const states = (o: Order, evidence: NotificationEvidence = none) => Object.fromEntries(deriveSteps(o, evidence).map((s) => [s.key, s.state]));

describe('deriveSteps: never claims more than the API proves', () => {
  it('PENDING: only the acceptance is proved, everything else waits', () => {
    expect(states(order())).toEqual({
      accepted: 'done',
      stock: 'waiting',
      payment: 'waiting',
      outcome: 'waiting',
      notification: 'waiting',
    });
  });

  it('CONFIRMED proves stock reserved and wallet charged', () => {
    expect(states(order({ status: 'CONFIRMED' }))).toMatchObject({ stock: 'done', payment: 'done', outcome: 'done' });
  });

  it('OUT_OF_STOCK: stock failed, payment never ran', () => {
    expect(states(order({ status: 'CANCELLED', cancelReason: 'OUT_OF_STOCK' }))).toMatchObject({
      stock: 'failed',
      payment: 'skipped',
      outcome: 'failed',
    });
  });

  it('PAYMENT_FAILED: stock was reserved then released (compensation), charge failed', () => {
    expect(states(order({ status: 'CANCELLED', cancelReason: 'PAYMENT_FAILED' }))).toMatchObject({
      stock: 'compensated',
      payment: 'failed',
      outcome: 'failed',
    });
  });

  it('TIMEOUT: how far Inventory and Payment got is unknown', () => {
    expect(states(order({ status: 'CANCELLED', cancelReason: 'TIMEOUT' }))).toMatchObject({
      stock: 'unknown',
      payment: 'unknown',
      outcome: 'failed',
    });
  });

  it('CANCELLED_BY_CUSTOMER: whether stock was held or money taken is unknown, so neither is claimed', () => {
    const steps = deriveSteps(order({ status: 'CANCELLED', cancelReason: 'CANCELLED_BY_CUSTOMER' }), { found: null, gaveUp: false });
    expect(Object.fromEntries(steps.map((s) => [s.key, s.state]))).toMatchObject({ stock: 'unknown', payment: 'unknown', outcome: 'failed' });
    expect(steps.find((s) => s.key === 'payment')!.title).toBe('Refunded if it was charged');
    expect(steps.find((s) => s.key === 'stock')!.title).toBe('Released if it was held');
  });

  it('notification is done only once it was actually found', () => {
    const confirmed = order({ status: 'CONFIRMED' });
    const found = { id: 1, orderId: confirmed.orderId, type: 'ORDER_CONFIRMED' as const, message: 'Your order is confirmed', createdAt: '' };
    expect(states(confirmed).notification).toBe('waiting');
    expect(states(confirmed, { found, gaveUp: false }).notification).toBe('done');
    expect(states(confirmed, { found: null, gaveUp: true }).notification).toBe('unknown');
  });
});

describe('summarize', () => {
  const failed = order({ status: 'CANCELLED', cancelReason: 'PAYMENT_FAILED', totalAmount: 2499 });

  it('explains a missing wallet', () => {
    expect(summarize(failed, 'none')).toMatch(/no wallet for this account/);
  });

  it('CANCELLED_BY_CUSTOMER says the customer did it and what is undone', () => {
    const mine = order({ status: 'CANCELLED', cancelReason: 'CANCELLED_BY_CUSTOMER' });
    expect(summarize(mine, null)).toMatch(/You cancelled it while it was still pending/);
    expect(reasonText('CANCELLED_BY_CUSTOMER')).toBe('cancelled by you');
  });

  it('explains a balance below the total, with both amounts', () => {
    expect(summarize(failed, { balance: 1000 })).toMatch(/₹1,000\.00.*₹2,499\.00/);
  });
});
