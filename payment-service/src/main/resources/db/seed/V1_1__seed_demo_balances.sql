-- Demo wallets for local runs. Lives in db/seed, a separate Flyway location, so a production setup can leave it out.
-- Use these ids in the X-Customer-Id header when placing orders.
INSERT INTO customer_balances (customer_id, balance, currency, updated_at) VALUES
    ('cust-alice', 50000.00, 'INR', UTC_TIMESTAMP(6)), -- plenty: orders get CONFIRMED
    ('cust-bob',    1000.00, 'INR', UTC_TIMESTAMP(6)), -- enough for a cap or a mug, not a hoodie
    ('cust-broke',     0.00, 'INR', UTC_TIMESTAMP(6)); -- every order fails payment
