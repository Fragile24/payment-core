CREATE INDEX idx_payment_projection_status_updated_at
    ON payment_projection (status, updated_at DESC, payment_id DESC);

CREATE INDEX idx_payment_projection_currency_updated_at
    ON payment_projection (currency, updated_at DESC, payment_id DESC);

CREATE INDEX idx_payment_projection_updated_at
    ON payment_projection (updated_at DESC, payment_id DESC);

CREATE INDEX idx_reconciliation_runs_started_at
    ON reconciliation_runs (started_at DESC, id DESC);
