import { afterEach, describe, expect, it, vi } from 'vitest';
import { readClaims, isExpired } from '../auth/jwt';
import { fakeToken, installFakeApi } from '../test/fakeApi';
import { ApiError, NetworkError, request, setUnauthorizedListener } from './client';

afterEach(() => {
  vi.unstubAllGlobals();
  setUnauthorizedListener(null);
});

describe('request', () => {
  it('sends the bearer token and returns the correlation id', async () => {
    const api = installFakeApi().on('GET /api/wallet', { body: { balance: 5 }, headers: { 'X-Correlation-Id': 'abc-1' } });
    const res = await request<{ balance: number }>('/api/wallet', { token: 'T' });
    expect(res).toEqual({ data: { balance: 5 }, correlationId: 'abc-1' });
    expect(api.calls[0].headers.Authorization).toBe('Bearer T');
  });

  it('keeps one id when gateway and service both send X-Correlation-Id', async () => {
    installFakeApi().on('GET /api/products', { body: [], headers: { 'X-Correlation-Id': 'same-1, same-1' } });
    expect((await request('/api/products')).correlationId).toBe('same-1');
  });

  it('turns a ProblemDetail into an ApiError with detail, Retry-After and correlation id', async () => {
    installFakeApi().on('POST /api/orders', {
      status: 429,
      body: { title: 'Too Many Requests', status: 429, detail: 'Slow down' },
      headers: { 'Retry-After': '1', 'X-Correlation-Id': 'rl-9' },
    });
    const error = await request('/api/orders', { method: 'POST', token: 'T', body: {} }).catch((e) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 429, detail: 'Slow down', retryAfterSeconds: 1, correlationId: 'rl-9' });
  });

  it('a 401 with a token signs the user out; a 401 on log-in (no token) does not', async () => {
    const listener = vi.fn();
    setUnauthorizedListener(listener);
    installFakeApi()
      .on('GET /api/orders', { status: 401, body: { title: 'Unauthorized' } })
      .on('POST /api/auth/login', { status: 401, body: { title: 'Unauthorized', detail: 'Invalid email or password' } });
    await request('/api/auth/login', { method: 'POST', body: {} }).catch(() => {});
    expect(listener).not.toHaveBeenCalled();
    await request('/api/orders', { token: 'expired' }).catch(() => {});
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('an unreachable gateway is a NetworkError, not a crash', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await expect(request('/api/products')).rejects.toBeInstanceOf(NetworkError);
  });
});

describe('readClaims', () => {
  it('reads sub and exp from the payload', () => {
    const claims = readClaims(fakeToken({ sub: 'cust-bob', exp: 2_000_000_000 }));
    expect(claims).toMatchObject({ sub: 'cust-bob', exp: 2_000_000_000 });
  });

  it('rejects garbage and spots an expired token', () => {
    expect(readClaims('not-a-jwt')).toBeNull();
    expect(readClaims('a.%%%.c')).toBeNull();
    expect(isExpired({ sub: 'x', exp: 1000 }, 1_000_001)).toBe(true);
  });
});
