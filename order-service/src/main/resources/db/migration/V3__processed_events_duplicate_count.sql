-- processed_events gets a redelivery counter. The duplicate check now updates it ("ON DUPLICATE KEY UPDATE
-- duplicate_count = duplicate_count + 1"), which MySQL reports as 2 affected rows, so a duplicate can be told apart
-- from a new row (1) whatever the driver's CLIENT_FOUND_ROWS setting. The old no-op update was reported as 1 for a
-- duplicate by MySQL Connector/J's default settings, so duplicates looked new (found in M3).
ALTER TABLE processed_events ADD COLUMN duplicate_count INT NOT NULL DEFAULT 0;
