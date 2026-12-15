CREATE TABLE scheduled_payment_sync (
    scheduled_payment_id UUID PRIMARY KEY,
    scheduled_at TIMESTAMPTZ NOT NULL,
    execution_deadline TIMESTAMPTZ NOT NULL,
    desired_state VARCHAR(16) NOT NULL CHECK (desired_state IN ('PRESENT', 'ABSENT')),
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL,
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    synchronized_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT chk_scheduled_payment_sync_deadline
        CHECK (execution_deadline = scheduled_at + INTERVAL '10 minutes'),

    CONSTRAINT chk_scheduled_payment_sync_lease
        CHECK ((lease_token IS NULL) = (lease_until IS NULL)),

    CONSTRAINT chk_scheduled_payment_sync_timestamps
        CHECK (
            isfinite(scheduled_at)
            AND isfinite(execution_deadline)
            AND isfinite(next_attempt_at)
            AND isfinite(created_at)
            AND isfinite(updated_at)
            AND (lease_until IS NULL OR isfinite(lease_until))
            AND (synchronized_at IS NULL OR isfinite(synchronized_at))
        )
);

CREATE INDEX idx_scheduled_payment_sync_pending
    ON scheduled_payment_sync (next_attempt_at, scheduled_payment_id)
    WHERE synchronized_at IS NULL;

CREATE INDEX idx_scheduled_payment_sync_absence_recheck
    ON scheduled_payment_sync (execution_deadline, scheduled_payment_id)
    WHERE desired_state = 'ABSENT' AND synchronized_at IS NOT NULL;

CREATE INDEX idx_scheduled_payment_sync_cleanup
    ON scheduled_payment_sync (synchronized_at, scheduled_payment_id)
    WHERE desired_state = 'ABSENT' AND lease_token IS NULL AND synchronized_at IS NOT NULL;

CREATE FUNCTION record_scheduled_payment_sync()
    RETURNS TRIGGER
    LANGUAGE plpgsql
    SET search_path FROM CURRENT
AS $$
DECLARE
    recorded_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO scheduled_payment_sync (
            scheduled_payment_id, scheduled_at, execution_deadline,
            desired_state, next_attempt_at, created_at, updated_at
        )
        VALUES (NEW.id, NEW.scheduled_at, NEW.execution_deadline, 'PRESENT', recorded_at, recorded_at, recorded_at);
    ELSIF TG_OP = 'DELETE' THEN
        INSERT INTO scheduled_payment_sync (
            scheduled_payment_id, scheduled_at, execution_deadline,
            desired_state, revision, next_attempt_at, created_at, updated_at
        )
        VALUES (OLD.id, OLD.scheduled_at, OLD.execution_deadline, 'ABSENT', 2, recorded_at, recorded_at, recorded_at)
        ON CONFLICT (scheduled_payment_id) DO UPDATE SET
            desired_state = 'ABSENT',
            revision = scheduled_payment_sync.revision + 1,
            attempt_count = 0,
            next_attempt_at = EXCLUDED.next_attempt_at,
            synchronized_at = NULL,
            last_error_code = NULL,
            updated_at = EXCLUDED.updated_at;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_scheduled_payment_sync
    AFTER INSERT OR DELETE ON scheduled_payment
    FOR EACH ROW
    EXECUTE FUNCTION record_scheduled_payment_sync();

-- Register existing retained instructions for reconciliation.
INSERT INTO scheduled_payment_sync (
    scheduled_payment_id, scheduled_at, execution_deadline, desired_state, next_attempt_at, created_at, updated_at
)
SELECT id, scheduled_at, execution_deadline, 'PRESENT', clock_timestamp(), clock_timestamp(), clock_timestamp()
FROM scheduled_payment
WHERE status = 'SCHEDULED';
