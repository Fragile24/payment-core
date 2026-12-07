-- Query-driven index optimizations.
--
-- 1. Replace the full-table outbox (status, next_attempt_at) index — which
--    bloated with PUBLISHED and FAILED rows — with small partial indexes for
--    PENDING dispatching/counting and created_at indexes for ops listing.
-- 2. Extend reconciliation_findings(run_id) to (run_id, created_at ASC, id ASC)
--    so run detail queries stream findings in order without an extra sort.
-- 3. Add a composite (status, currency, updated_at DESC, payment_id DESC) index
--    on payment_projection for the common combined filter.

DROP INDEX idx_outbox_events_due;

CREATE INDEX idx_outbox_events_pending_due
    ON outbox_events (next_attempt_at, created_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_events_pending_created_at
    ON outbox_events (created_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_events_published_created_at
    ON outbox_events (created_at DESC)
    WHERE status = 'PUBLISHED';

CREATE INDEX idx_outbox_events_created_at
    ON outbox_events (created_at DESC, id DESC);

DROP INDEX idx_reconciliation_findings_run;

CREATE INDEX idx_reconciliation_findings_run_created
    ON reconciliation_findings (run_id, created_at ASC, id ASC);

CREATE INDEX idx_payment_projection_status_currency_updated_at
    ON payment_projection (status, currency, updated_at DESC, payment_id DESC);
