import { describe, expect, it } from 'vitest';
import { formatMoney, sumLines } from './money';
import { formatElapsed } from './time';

describe('money', () => {
  it('formats INR with Indian digit grouping and two decimals', () => {
    expect(formatMoney(998, 'INR')).toBe('₹998.00');
    expect(formatMoney(123456.5, 'INR')).toBe('₹1,23,456.50');
  });

  it('sums the order slip without floating-point drift', () => {
    expect(sumLines([{ price: 0.1, quantity: 1 }, { price: 0.2, quantity: 1 }])).toBe(0.3);
    expect(sumLines([{ price: 349, quantity: 3 }, { price: 499, quantity: 2 }])).toBe(2045);
  });
});

describe('formatElapsed', () => {
  it('shows tenths under a minute and minutes above', () => {
    expect(formatElapsed(1420)).toBe('1.4 s');
    expect(formatElapsed(125_000)).toBe('2 min 05 s');
  });
});
