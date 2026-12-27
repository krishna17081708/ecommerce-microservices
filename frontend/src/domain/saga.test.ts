import { describe, expect, it } from 'vitest';
import type { Order } from '../api/types';
import { order as makeOrder } from '../test/fakeApi';
import { deriveSteps, summarize, type NotificationEvidence } from './saga';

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

  it('explains a missing wallet (new sign-ups)', () => {
    expect(summarize(failed, 'none')).toMatch(/no wallet yet/);
  });

  it('explains a balance below the total, with both amounts', () => {
    expect(summarize(failed, { balance: 1000 })).toMatch(/₹1,000\.00.*₹2,499\.00/);
  });
});
