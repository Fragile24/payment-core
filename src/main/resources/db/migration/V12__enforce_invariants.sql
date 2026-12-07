-- Invariant enforcement index update.
--
-- OutboxEvent.isPublishableNow() treats NULL next_attempt_at on PENDING rows as
-- immediately publishable. Indexing COALESCE(next_attempt_at, created_at)
-- guarantees no PENDING row with a NULL next_attempt_at is ever stranded while
-- keeping due-event polling a zero-sort partial index scan.

DROP INDEX idx_outbox_events_pending_due;

CREATE INDEX idx_outbox_events_pending_due
    ON outbox_events (COALESCE(next_attempt_at, created_at), created_at)
    WHERE status = 'PENDING';
