-- Retention indexes for batched time-based cleanup jobs.
--
-- idempotency_keys already has idx_idempotency_keys_created_at (V4).
-- These two indexes keep batched deletion of processed_events and already-
-- published outbox rows from degrading into sequential scans as tables grow.

CREATE INDEX idx_processed_events_processed_at
    ON processed_events (processed_at);

CREATE INDEX idx_outbox_events_published_at
    ON outbox_events (published_at)
    WHERE status = 'PUBLISHED';
