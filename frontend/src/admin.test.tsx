import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AppRoutes } from './App';
import { AuthProvider } from './auth/AuthContext';
import { eventPhrase, formatAge, formatOffset, inPipelineOrder, verdict } from './domain/ops';
import { fakeToken, installFakeApi, PRODUCTS, signInForTest } from './test/fakeApi';

function renderAt(path: string) {
  return render(
    <AuthProvider>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
      </MemoryRouter>
    </AuthProvider>,
  );
}

afterEach(() => vi.unstubAllGlobals());

const NOW = '2026-12-27T10:00:30.000Z';
const ORDER_ID = '7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7';

function service(name: string, up = true) {
  return { name, up, status: up ? 'UP' : 'DOWN', latencyMs: 12, detail: up ? null : 'service unreachable' };
}

function overview(overrides: Record<string, unknown> = {}) {
  return {
    generatedAt: NOW,
    services: ['admin', 'payment', 'gateway', 'order', 'inventory', 'notification', 'auth'].map((n) => service(n)),
    orders: {
      data: {
        summary: {
          total: 12,
          byStatus: { PENDING: 0, CONFIRMED: 9, CANCELLED: 3 },
          cancelledByReason: { PAYMENT_FAILED: 2, OUT_OF_STOCK: 1 },
          pending: 0,
          oldestPendingCreatedAt: null,
          timeoutSeconds: 120,
          now: NOW,
        },
        stuck: [],
        stuckAfterSeconds: 10,
      },
      error: null,
    },
    recentOrders: {
      data: [
        {
          orderId: ORDER_ID,
          customerId: 'cust-alice',
          status: 'CONFIRMED',
          cancelReason: null,
          totalAmount: 998,
          currency: 'INR',
          correlationId: 'demo-1',
          createdAt: '2026-12-27T10:00:00.000Z',
          updatedAt: '2026-12-27T10:00:01.000Z',
          items: [],
        },
      ],
      error: null,
    },
    stock: {
      data: [{ productId: 'cap-black', name: 'Black Cap', stockReceived: 30, available: 28, reserved: 0, committed: 2, reconciles: true }],
      error: null,
    },
    reservations: { data: { COMMITTED: 9, REJECTED: 1 }, error: null },
    payments: { data: { CHARGED: 9, FAILED: 2 }, error: null },
    deadLetters: { data: { total: 0, latest: [] }, error: null },
    eventLog: { data: { records: 41, distinctEvents: 40, lastReceivedAt: NOW }, error: null },
    ...overrides,
  };
}

function report(status: 'OK' | 'VIOLATED' | 'UNKNOWN' = 'OK') {
  return {
    checkedAt: NOW,
    consistent: status === 'OK',
    settledOrders: 12,
    inFlightOrders: 0,
    kafkaRecords: 41,
    distinctEvents: 40,
    duplicatesSkipped: 1,
    settleGraceSeconds: 10,
    rules: [1, 2, 3, 4, 5, 6].map((id) => ({
      id,
      title: `Rule ${id}`,
      status: id === 3 ? status : 'OK',
      checked: 12,
      violationCount: id === 3 && status === 'VIOLATED' ? 1 : 0,
      violations: id === 3 && status === 'VIOLATED' ? [`order ${ORDER_ID} is CONFIRMED but its payment is REFUNDED`] : [],
      note: id === 3 && status === 'UNKNOWN' ? 'cannot check: payment is unavailable' : null,
    })),
    warnings: status === 'UNKNOWN' ? ['payment: payments unavailable (service unreachable)'] : [],
  };
}

function adminApi(o = overview(), r = report()) {
  return installFakeApi().on('GET /api/admin/overview', { body: o }).on('GET /api/admin/consistency', { body: r });
}

describe('who sees the dashboard', () => {
  it('the demo admin logs in and lands on Operations, not the shop', async () => {
    adminApi().on('POST /api/auth/login', {
      body: { accessToken: fakeToken({ sub: 'admin-ops', role: 'ADMIN' }), tokenType: 'Bearer', expiresIn: 900 },
    });
    renderAt('/login');
    await userEvent.click(await screen.findByRole('button', { name: /admin@concord\.test/ }));
    await userEvent.click(screen.getByRole('button', { name: 'Log in' }));
    expect(await screen.findByRole('heading', { name: 'Operations' })).toBeInTheDocument();
    expect(screen.queryByText('Wallet')).not.toBeInTheDocument();
  });

  it('a customer who opens /admin is sent to the catalogue', async () => {
    signInForTest();
    installFakeApi()
      .on('GET /api/products', { body: PRODUCTS })
      .on('GET /api/orders?limit=1', { body: [] })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 100, currency: 'INR' } });
    renderAt('/admin');
    expect(await screen.findByRole('heading', { name: 'The catalogue' })).toBeInTheDocument();
  });
});

describe('operations dashboard', () => {
  it('shows every service in pipeline order, the order register and a consistent report', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    adminApi();
    renderAt('/admin');
    const services = await screen.findByRole('list', { name: 'Service health' });
    const names = within(services).getAllByRole('listitem').map((li) => li.querySelector('.service__name')?.textContent);
    expect(names).toEqual(['Gateway', 'Auth', 'Order', 'Inventory', 'Payment', 'Notification', 'Admin']);
    expect(screen.getByText('all up')).toBeInTheDocument();
    expect(screen.getByText('Nothing pending.')).toBeInTheDocument();
    expect(await screen.findByText('Consistent')).toBeInTheDocument();
    expect(screen.getByText(/1 redelivered copy/)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /open the trace of order 7f3c9a2e/i })).toHaveAttribute('href', `/admin/orders/${ORDER_ID}`);
  });

  it('during a Payment crash: payment down, stuck orders framed, the report says it cannot tell', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    const crashed = overview({
      services: ['gateway', 'payment'].map((n) => service(n, n !== 'payment')),
      payments: { data: null, error: 'service unreachable' },
    });
    const orders = crashed.orders as { data: { summary: { pending: number }; stuck: unknown[] } };
    orders.data.summary.pending = 2;
    orders.data.stuck = [
      { orderId: ORDER_ID, customerId: 'cust-bob', createdAt: NOW, ageSeconds: 14, correlationId: 'demo-2' },
      { orderId: '1b2c3d4e-0000-0000-0000-000000000000', customerId: 'cust-alice', createdAt: NOW, ageSeconds: 12, correlationId: 'demo-3' },
    ];
    adminApi(crashed, report('UNKNOWN'));
    renderAt('/admin');

    expect(await screen.findByText('1 down')).toBeInTheDocument();
    const stuck = screen.getByRole('region', { name: '2 orders are stuck' });
    expect(within(stuck).getByText('cust-bob')).toBeInTheDocument();
    expect(within(stuck).getByText('14 s')).toBeInTheDocument();
    expect(screen.getByRole('region', { name: 'Payments: unavailable' })).toHaveTextContent('service unreachable');
    expect(await screen.findByText('Cannot tell')).toBeInTheDocument();
    expect(screen.getByText('cannot check: payment is unavailable')).toBeInTheDocument();
  });

  it('a broken rule lists its violation', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    adminApi(overview(), report('VIOLATED'));
    renderAt('/admin');
    expect(await screen.findByText('Inconsistent')).toBeInTheDocument();
    expect(screen.getByText(/is CONFIRMED but its payment is REFUNDED/)).toBeInTheDocument();
  });

  it('places the chosen number of demo orders and says how many went in', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    const api = adminApi().on('POST /api/admin/demo/orders', ({ body }) => ({
      body: {
        batchId: 'b1',
        requested: (body as { count: number }).count,
        placed: Array.from({ length: (body as { count: number }).count }, (_, i) => `o${i}`),
        failed: [],
        startedAt: NOW,
        tookMs: 321,
      },
    }));
    renderAt('/admin');
    await userEvent.click(await screen.findByRole('button', { name: '20' }));
    await userEvent.click(screen.getByRole('button', { name: 'Place 20 orders' }));
    expect(await screen.findByText(/20 placed in/)).toBeInTheDocument();
    expect(api.calls.find((c) => c.method === 'POST')?.body).toEqual({ count: 20 });
  });
});

describe('order trace', () => {
  it('lists events with their offsets and who has handled each; a waiting consumer is marked', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    installFakeApi().on(`GET /api/admin/orders/${ORDER_ID}/trace`, {
      body: {
        orderId: ORDER_ID,
        order: { data: overview().recentOrders.data[0], error: null },
        events: [
          {
            eventId: 'e1', eventType: 'OrderCreated', topic: 'order.events', producer: 'order',
            occurredAt: '2026-12-27T10:00:00.000Z', receivedAt: '2026-12-27T10:00:00.050Z', correlationId: 'demo-1',
            copiesInKafka: 1, payload: { customerId: 'cust-alice' },
            handledBy: [{ service: 'inventory', status: 'HANDLED', processedAt: '2026-12-27T10:00:00.120Z', duplicatesSkipped: 0, error: null }],
          },
          {
            eventId: 'e2', eventType: 'StockReserved', topic: 'inventory.events', producer: 'inventory',
            occurredAt: '2026-12-27T10:00:00.130Z', receivedAt: '2026-12-27T10:00:00.140Z', correlationId: 'demo-1',
            copiesInKafka: 2, payload: {},
            handledBy: [{ service: 'payment', status: 'NOT_YET', processedAt: null, duplicatesSkipped: 0, error: null }],
          },
        ],
        deadLetters: [],
        generatedAt: NOW,
      },
    });
    renderAt(`/admin/orders/${ORDER_ID}`);
    expect(await screen.findByText('Order created')).toBeInTheDocument();
    expect(screen.getByText('+0.00 s')).toBeInTheDocument();
    expect(screen.getByText('handled +0.12 s')).toBeInTheDocument();
    expect(screen.getByText('Stock reserved')).toBeInTheDocument();
    expect(screen.getByText('not handled yet')).toBeInTheDocument();
    expect(screen.getByText(/Kafka delivered it 2 times/)).toBeInTheDocument();
    expect(screen.getByText(/1 still to be handled/)).toBeInTheDocument();
    expect(screen.getByText('cust-alice')).toBeInTheDocument();
  });

  it('an unknown id says so instead of failing', async () => {
    signInForTest('admin@concord.test', { sub: 'admin-ops', role: 'ADMIN' });
    installFakeApi();
    renderAt('/admin/orders/nope');
    expect(await screen.findByText('No order and no events with this id.')).toBeInTheDocument();
  });
});

describe('ops formatting', () => {
  it('formats ages, offsets, event names and the verdict', () => {
    expect(formatAge(47.9)).toBe('47 s');
    expect(formatAge(185)).toBe('3 min');
    expect(formatOffset(420)).toBe('+0.42 s');
    expect(formatOffset(65_000)).toBe('+1 min 05 s');
    expect(eventPhrase('PaymentSucceeded')).toBe('Payment succeeded');
    expect(eventPhrase(null)).toBe('Unreadable record');
    expect(verdict([{ status: 'OK' }, { status: 'UNKNOWN' }]).word).toBe('Cannot tell');
    expect(verdict([{ status: 'UNKNOWN' }, { status: 'VIOLATED' }]).word).toBe('Inconsistent');
    expect(inPipelineOrder([service('admin'), service('zeta'), service('gateway')]).map((s) => s.name)).toEqual(['gateway', 'admin', 'zeta']);
  });
});
