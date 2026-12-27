import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AppRoutes } from './App';
import { AuthProvider } from './auth/AuthContext';
import { fakeToken, installFakeApi, order, PRODUCTS, signInForTest } from './test/fakeApi';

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

describe('log in', () => {
  it('redirects to log-in without a token, and logs in with a demo customer', async () => {
    installFakeApi()
      .on('POST /api/auth/login', ({ body }) =>
        (body as { password: string }).password === 'concord-demo-123'
          ? { body: { accessToken: fakeToken(), tokenType: 'Bearer', expiresIn: 900 } }
          : { status: 401, body: { title: 'Unauthorized', detail: 'Invalid email or password' } },
      )
      .on('GET /api/products', { body: PRODUCTS })
      .on('GET /api/orders?limit=1', { body: [] })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 48004, currency: 'INR' } });

    renderAt('/');
    expect(await screen.findByRole('heading', { name: /watch four services/i })).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: /alice@concord\.test/ }));
    await userEvent.click(screen.getByRole('button', { name: 'Log in' }));

    expect(await screen.findByRole('heading', { name: 'The catalogue' })).toBeInTheDocument();
    expect(await screen.findByText('₹48,004.00')).toBeInTheDocument();
  });

  it('after a deliberate log-out, the next log-in starts at the catalogue, not the last page', async () => {
    signInForTest();
    installFakeApi()
      .on('POST /api/auth/login', { body: { accessToken: fakeToken({ sub: 'cust-broke' }), tokenType: 'Bearer', expiresIn: 900 } })
      .on('GET /api/orders?limit=50', { body: [] })
      .on('GET /api/products', { body: PRODUCTS })
      .on('GET /api/orders?limit=1', { body: [] })
      .on('GET /api/wallet', { body: { customerId: 'cust-broke', balance: 0, currency: 'INR' } });
    renderAt('/orders');
    await userEvent.click(await screen.findByRole('button', { name: 'Log out' }));

    await userEvent.type(await screen.findByLabelText('Email'), 'broke@concord.test');
    await userEvent.type(screen.getByLabelText('Password'), 'concord-demo-123');
    await userEvent.click(screen.getByRole('button', { name: 'Log in' }));
    expect(await screen.findByRole('heading', { name: 'The catalogue' })).toBeInTheDocument();
  });

  it('a wrong password stays on the form with a clear message', async () => {
    installFakeApi().on('POST /api/auth/login', { status: 401, body: { title: 'Unauthorized', detail: 'Invalid email or password' } });
    renderAt('/login');
    await userEvent.type(screen.getByLabelText('Email'), 'alice@concord.test');
    await userEvent.type(screen.getByLabelText('Password'), 'wrong-password');
    await userEvent.click(screen.getByRole('button', { name: 'Log in' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Wrong email or password');
  });
});

describe('catalogue and placing an order', () => {
  function catalogueApi() {
    return installFakeApi()
      .on('GET /api/products', { body: PRODUCTS })
      .on('GET /api/orders?limit=1', { body: [] })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 48004, currency: 'INR' } });
  }

  it('builds the slip from the steppers and posts only product ids and quantities', async () => {
    signInForTest();
    const api = catalogueApi()
      .on('POST /api/orders', { status: 201, body: order(), headers: { 'X-Correlation-Id': 'm8-test-1' } })
      .on('GET /api/orders/7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7', { body: order() });
    renderAt('/');

    await userEvent.click(await screen.findByRole('button', { name: 'One more Black Cap' }));
    await userEvent.click(screen.getByRole('button', { name: 'One more Black Cap' }));
    const slip = screen.getByRole('complementary', { name: 'Order slip' });
    expect(within(slip).getAllByText('₹998.00').length).toBeGreaterThan(0);

    await userEvent.click(screen.getByRole('button', { name: 'Place order' }));
    expect(api.calls.find((c) => c.method === 'POST')?.body).toEqual({ items: [{ productId: 'cap-black', quantity: 2 }] });
    expect(await screen.findByRole('heading', { name: /order status/i })).toBeInTheDocument(); // landed on the order page
    expect(screen.queryByText('m8-test-1')).not.toBeInTheDocument(); // the correlation id is not shown
  });

  it('warns when more is chosen than in reserve', async () => {
    signInForTest();
    catalogueApi();
    renderAt('/');
    const input = await screen.findByRole('spinbutton', { name: 'Quantity of Flash-sale Sneakers' });
    await userEvent.clear(input);
    await userEvent.type(input, '7');
    expect(screen.getByText(/Inventory will reject this order/)).toBeInTheDocument();
  });

  it('a 503 while ordering says Inventory is down and that no order was created', async () => {
    signInForTest();
    catalogueApi().on('POST /api/orders', { status: 503, body: { title: 'Service Unavailable', detail: 'Products cannot be checked right now.' } });
    renderAt('/');
    await userEvent.click(await screen.findByRole('button', { name: 'One more Black Cap' }));
    await userEvent.click(screen.getByRole('button', { name: 'Place order' }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/no order was created/);
  });
});

describe('order page', () => {
  it('polls PENDING → CONFIRMED, then finds the notification', async () => {
    signInForTest();
    let polls = 0;
    const id = '7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7';
    installFakeApi()
      .on(`GET /api/orders/${id}`, () => ({ body: order({ status: ++polls < 2 ? 'PENDING' : 'CONFIRMED' }) }))
      .on('GET /api/notifications?limit=20', { body: [{ id: 1, orderId: id, type: 'ORDER_CONFIRMED', message: 'Your order is confirmed', createdAt: '2026-12-27T09:02:06Z' }] })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 47006, currency: 'INR' } });
    renderAt(`/orders/${id}`);

    expect(await screen.findByRole('heading', { name: /Order status: Pending/ })).toBeInTheDocument();
    expect(await screen.findByRole('heading', { name: /Order status: Confirmed/ }, { timeout: 3000 })).toBeInTheDocument();
    expect(screen.getByText('Wallet charged')).toBeInTheDocument();
    expect(await screen.findByText(/ORDER_CONFIRMED: “Your order is confirmed”/, {}, { timeout: 3000 })).toBeInTheDocument();
  });

  it('a pending order can be cancelled in two steps; the page shows it at once', async () => {
    signInForTest();
    const id = '7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7';
    let cancelled = false;
    const api = installFakeApi()
      .on(`GET /api/orders/${id}`, () => ({ body: order(cancelled ? { status: 'CANCELLED', cancelReason: 'CANCELLED_BY_CUSTOMER' } : {}) }))
      .on(`POST /api/orders/${id}/cancel`, () => {
        cancelled = true;
        return { body: order({ status: 'CANCELLED', cancelReason: 'CANCELLED_BY_CUSTOMER' }) };
      })
      .on('GET /api/notifications?limit=20', { body: [] })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 47006, currency: 'INR' } });
    renderAt(`/orders/${id}`);
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Cancel order' }));
    expect(api.calls.some((c) => c.method === 'POST')).toBe(false); // the first click only asks
    await user.click(screen.getByRole('button', { name: 'Yes, cancel' }));

    expect(await screen.findByRole('heading', { name: /Order status: Cancelled/ })).toBeInTheDocument();
    expect(screen.getByText('cancelled by you')).toBeInTheDocument();
    expect(screen.getByText('Refunded if it was charged')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Cancel order' })).not.toBeInTheDocument();
    expect(api.calls.filter((c) => c.method === 'POST' && c.path === `/api/orders/${id}/cancel`)).toHaveLength(1);
  });

  it('cancelling too late (409) says the services already decided, without a scary error', async () => {
    signInForTest();
    const id = '7f3c9a2e-41b0-4d8e-9c55-0e2a8f61d4b7';
    installFakeApi()
      .on(`GET /api/orders/${id}`, { body: order() }) // the poll has not seen the confirmation yet
      .on(`POST /api/orders/${id}/cancel`, {
        status: 409,
        body: { title: 'Conflict', status: 409, detail: 'Order is already CONFIRMED', orderStatus: 'CONFIRMED' },
      })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 47006, currency: 'INR' } });
    renderAt(`/orders/${id}`);
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Cancel order' }));
    await user.click(screen.getByRole('button', { name: 'Yes, cancel' }));
    expect(await screen.findByText(/Too late: the services had already confirmed it/)).toBeInTheDocument();
  });

  it('a new account’s wallet shows as opening until Payment has created it; ordering waits for it', async () => {
    signInForTest('new@concord.test', { sub: 'user-123' });
    let walletReads = 0;
    installFakeApi()
      .on('GET /api/products', { body: PRODUCTS })
      .on('GET /api/orders?limit=1', { body: [] })
      .on('GET /api/wallet', () =>
        ++walletReads < 3
          ? { status: 404, body: { title: 'Not Found', detail: 'No balance for user-123' } }
          : { body: { customerId: 'user-123', balance: 5000, currency: 'INR' } },
      );
    renderAt('/');

    expect(await screen.findByText('Opening wallet…')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Opening your wallet…' })).toBeDisabled();
    expect(await screen.findByText('₹5,000.00', {}, { timeout: 3000 })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Place order' })).toBeInTheDocument();
  });

  it('someone else’s order is a 404 page, not a crash', async () => {
    signInForTest();
    installFakeApi()
      .on('GET /api/orders/not-mine', { status: 404, body: { title: 'Not Found', detail: 'Order not-mine not found' } })
      .on('GET /api/wallet', { body: { customerId: 'cust-alice', balance: 1, currency: 'INR' } });
    renderAt('/orders/not-mine');
    expect(await screen.findByRole('heading', { name: 'No such order' })).toBeInTheDocument();
  });
});
