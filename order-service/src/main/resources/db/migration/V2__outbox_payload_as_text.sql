-- The JSON column type re-parses the payload: it reorders keys and stores numbers as floating point, so a total of
-- 3998.00 was published as 3998.0. Money must travel exactly as written, so store the serialized event as plain text.
-- (V1 is already applied in existing databases, so this is a new migration instead of an edit.)
ALTER TABLE outbox MODIFY payload MEDIUMTEXT NOT NULL;
