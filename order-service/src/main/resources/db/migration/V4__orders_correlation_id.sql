-- M4: keep the correlation id of the request that created the order. The stuck-order checker cancels orders long after
-- that request ended, and its OrderCancelled event (and log lines) must still carry the same id, so the whole saga can
-- be found with one search. NULL for orders created before M4.
ALTER TABLE orders ADD COLUMN correlation_id VARCHAR(64) NULL;
