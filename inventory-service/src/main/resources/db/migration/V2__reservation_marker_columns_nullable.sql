-- M3: a cancellation marker (status CANCELLED) is stored when OrderCancelled arrives before OrderCreated. At that point
-- Inventory doesn't know the amount or currency (OrderCancelled doesn't carry them), so these columns must allow NULL.
-- (V1 is already applied in existing databases, so this is a new migration instead of an edit.)
ALTER TABLE reservations
    MODIFY total_amount DECIMAL(12,2) NULL,
    MODIFY currency     CHAR(3)       NULL;
