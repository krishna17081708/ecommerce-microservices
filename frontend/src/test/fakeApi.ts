import { vi } from 'vitest';

/**
 * A tiny fake of the gateway for component tests: routes "METHOD /path" to a handler and records
 * every call. Handlers return {status, body, headers}; anything unrouted answers 404.
 */
export interface FakeResponse {
  status?: number;
  body?: unknown;
  headers?: Record<string, string>;
}
type Handler = (init: { body: unknown; headers: Record<string, string>; url: URL }) => FakeResponse;

export interface FakeApi {
  on(route: string, handler: Handler | FakeResponse): FakeApi;
  calls: { method: string; path: string; body: unknown; headers: Record<string, string> }[];
}

export function installFakeApi(): FakeApi {
  const routes = new Map<string, Handler>();
  const calls: FakeApi['calls'] = [];
  const api: FakeApi = {
    on(route, handler) {
      routes.set(route, typeof handler === 'function' ? handler : () => handler);
      return api;
    },
    calls,
  };

  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init: RequestInit = {}) => {
      const url = new URL(input);
      const method = (init.method ?? 'GET').toUpperCase();
      const headers = (init.headers ?? {}) as Record<string, string>;
      const body = typeof init.body === 'string' ? JSON.parse(init.body) : undefined;
      calls.push({ method, path: url.pathname + url.search, body, headers });
      const handler = routes.get(`${method} ${url.pathname}${url.search}`) ?? routes.get(`${method} ${url.pathname}`);
      const res = handler ? handler({ body, headers, url }) : { status: 404, body: { title: 'Not Found', status: 404 } };
      return new Response(res.body === undefined ? null : JSON.stringify(res.body), {
        status: res.status ?? 200,
        headers: { 'Content-Type': 'application/json', 'X-Correlation-Id': 'test-corr-1', ...res.headers },
      });
    }),
  );
  return api;
}

/** An unsigned JWT-shaped token: the frontend only reads the payload, the gateway verifies it. */
export function fakeToken(claims: Record<string, unknown> = {}): string {
  const enc = (o: unknown) => btoa(JSON.stringify(o)).replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_');
  const payload = { sub: 'cust-alice', role: 'CUSTOMER', exp: Math.floor(Date.now() / 1000) + 900, ...claims };
  return `${enc({ alg: 'RS256' })}.${enc(payload)}.sig`;
}

export function signInForTest(email = 'alice@concord.test', claims?: Record<string, unknown>): string {
  const token = fakeToken(claims);
  sessionStorage.setItem('concord.session', JSON.stringify({ token, email }));
  return token;
}

export const PRODUCTS = [
  { id: 'cap-black', name: 'Black Cap', price: 499.0, currency: 'INR', available: 30 },
  { id: 'sneakers-flash', name: 'Flash-sale Sneakers', price: 2499.0, currency: 'INR', available: 5 },
];

export function order(overrides: Record<string, unknown> = {}) {
  return {
    orderId: '7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7',
    status: 'PENDING',
    totalAmount: 998.0,
    currency: 'INR',
    cancelReason: null,
    createdAt: '2026-12-27T09:02:05.112Z',
    items: [{ productId: 'cap-black', productName: 'Black Cap', unitPrice: 499.0, quantity: 2 }],
    ...overrides,
  };
}
