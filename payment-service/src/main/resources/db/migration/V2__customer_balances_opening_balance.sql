-- M9: the money a wallet started with (seeded, or the welcome balance of M8.5). With it, Payment can check its own
-- money rule from its own data (design §7, rule 3): opening_balance - balance = sum of this customer's CHARGED payments
-- (a refunded payment gave the money back). Before M9 that needed a snapshot taken at the start of a test.
ALTER TABLE customer_balances ADD COLUMN opening_balance DECIMAL(12,2) NOT NULL DEFAULT 0;

-- Existing wallets: today's balance plus what is still charged (the seed ran before this, as V1_1).
UPDATE customer_balances b
SET opening_balance = b.balance + COALESCE((
        SELECT SUM(p.amount) FROM payments p
        WHERE p.customer_id = b.customer_id AND p.status = 'CHARGED'), 0);
