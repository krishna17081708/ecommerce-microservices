-- M9: how many units this product has ever received into stock. With it, Inventory can check its own stock rule
-- from its own data (design §7, rule 2): stock_received - available = units held by RESERVED + COMMITTED reservations.
-- Before M9 that needed a snapshot taken at the start of a test. A future restock must raise both columns.
ALTER TABLE products ADD COLUMN stock_received INT NOT NULL DEFAULT 0;

-- Existing rows: what is still available plus what reservations hold right now (the seed ran before this, as V1_1).
UPDATE products p
SET stock_received = p.available + COALESCE((
        SELECT SUM(ri.quantity)
        FROM reservation_items ri
        JOIN reservations r ON r.order_id = ri.order_id
        WHERE ri.product_id = p.id AND r.status IN ('RESERVED', 'COMMITTED')), 0);

ALTER TABLE products ADD CONSTRAINT chk_products_stock_received CHECK (stock_received >= available);
