ALTER TABLE scheduled_payment_sync
    ADD COLUMN execution_retry_at TIMESTAMPTZ CHECK (isfinite(execution_retry_at));
