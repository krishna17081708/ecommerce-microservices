# Concord frontend (M8, M9)

Customer screens for Concord: log in / sign up, catalogue, place order, live order status, my orders, wallet,
notifications. Since M9 also the operations dashboard and per-order event trace for admins. React 19 + TypeScript + Vite; every request goes through the gateway.

## Run

Start the backend first (Docker services, the six services and the gateway, see the repository README). Then:

```sh
cd frontend
npm install
npm run dev        # http://localhost:5173 (the only origin the gateway's CORS allows)
```

The gateway address comes from `VITE_API_BASE_URL` (default `http://localhost:8080`). If your gateway runs on
another port, create `frontend/.env.local` (not committed):

```
VITE_API_BASE_URL=http://localhost:8088
```

Demo users: `alice@concord.test`, `bob@concord.test`, `broke@concord.test` (empty wallet), password
`concord-demo-123`. Since M8.5 a new sign-up gets a ₹5,000 demo wallet a moment after sign-up (the top bar shows "Opening wallet…" until
it exists), and a pending order can be cancelled from its order page.

Since M9, `admin@concord.test` (same password) opens **Operations** at `/admin`: every service's health, orders by
state with stuck ones framed, stock, payments, dead letters, the live consistency report, and a button that places
demo orders. Click an order for its event trace. To demo a crash: stop the Payment service, place 10 demo orders,
watch them turn stuck after 10 s, start Payment again and watch them settle.

## Check

```sh
npm test           # Vitest + Testing Library (fake API, no backend needed)
npm run lint       # oxlint
npm run build      # tsc -b, then vite build into dist/
```

Design notes: [PRODUCT.md](PRODUCT.md) (who it is for) and [DESIGN.md](DESIGN.md) (the visual system).
